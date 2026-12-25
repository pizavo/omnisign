package cz.pizavo.omnisign.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import tools.jackson.databind.DatabindException
import java.io.File

/**
 * Verifies [ServerConfigLoader] YAML parsing and the no-config fallback behavior.
 *
 * The loader does not consult the JAR's bundled `server.example.yml` as a fallback —
 * "no config found" deliberately means "use Kotlin defaults", and the validators in
 * `moduleWith` decide whether those defaults can start a server. These tests pin that
 * contract.
 */
class ServerConfigLoaderTest : FunSpec({

	val loader = ServerConfigLoader()

	test("load returns Kotlin defaults when explicit path does not exist (no classpath fallback)") {
		val unconfigured = ServerConfigLoader(processEnvironment = { null }, workingDirectory = tempdir())
		val config = unconfigured.load("/nonexistent/path.yml")
		config.listen.host shouldBe "127.0.0.1"
		config.listen.port shouldBe 18080
		config.development.shouldBeFalse()
		config.proxy.shouldBeNull()
		config.tls.shouldBeNull()
		config.cors.shouldBeNull()
		config.auth.shouldBeNull()
		config.operations.allowed shouldContainExactlyInAnyOrder setOf(AllowedOperation.VALIDATE)
		config.operations.certificateAliases.shouldBeNull()
	}

	test("load parses a YAML file with all fields") {
		val yaml = """
			listen:
			  host: "127.0.0.1"
			  port: 9090
			development: true
			proxy:
			  enabled: true
			  trusted:
			    - "127.0.0.1"
			    - "::1"
			auth:
			  enabled: true
			tls:
			  port: 9443
			  keystorePath: "/tmp/ks.p12"
			  keyAlias: "mykey"
			cors:
			  allowedOrigins:
			    - "https://example.com"
			maxFileSize: 52428800
		""".trimIndent()

		val tmpFile = File.createTempFile("server-test-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText(yaml)

		val config = loader.load(tmpFile.absolutePath)
		config.listen.host shouldBe "127.0.0.1"
		config.listen.port shouldBe 9090
		config.development.shouldBeTrue()
		config.proxy.shouldNotBeNull()
		config.proxy.enabled.shouldBeTrue()
		config.proxy.trusted shouldBe listOf("127.0.0.1", "::1")
		config.auth?.enabled.shouldBeTrue()

		config.tls.shouldNotBeNull()
		config.tls.port shouldBe 9443
		config.tls.keystorePath shouldBe "/tmp/ks.p12"
		config.tls.keyAlias shouldBe "mykey"

		config.cors.shouldNotBeNull()
		config.cors.allowedOrigins shouldBe listOf("https://example.com")

		config.maxFileSize shouldBe 52428800L
	}

	test("load rejects YAML that tries to set tls.keystorePassword (must use env var)") {
		val yaml = """
			tls:
			  keystorePath: "/tmp/ks.p12"
			  keystorePassword: "should-be-env-var"
		""".trimIndent()

		val tmpFile = File.createTempFile("server-tls-pwd-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText(yaml)

		val ex = shouldThrow<Exception> { loader.load(tmpFile.absolutePath) }
		ex.message.shouldNotBeNull()
		ex.message!! shouldContain "OMNISIGN_TLS_KEYSTORE_PASSWORD"
	}

	test("loadFromString rejects a keystore password in the block it belongs to, naming that block's variable") {
		val cases = listOf(
			Triple("tls:\n  keystorePath: /tmp/ks.p12", "tls.keystorePassword", "OMNISIGN_TLS_KEYSTORE_PASSWORD"),
			Triple("tls:\n  keystorePath: /tmp/ks.p12", "tls.privateKeyPassword", "OMNISIGN_TLS_PRIVATE_KEY_PASSWORD"),
			Triple(
				"operations:\n  allowed: [SIGN]",
				"operations.keystorePassword",
				"OMNISIGN_SIGNING_KEYSTORE_PASSWORD",
			),
			Triple(
				"operations:\n  signingKeystorePath: /tmp/signing.p12",
				"operations.signingKeystorePassword",
				"OMNISIGN_SIGNING_KEYSTORE_PASSWORD",
			),
		)
		for ((block, path, variable) in cases) {
			val ex = shouldThrow<Exception> {
				loader.loadFromString("$block\n  ${path.substringAfter('.')}: should-be-env-var")
			}

			val message = ex.message.shouldNotBeNull()
			message shouldContain "$path cannot be set in YAML. Set the $variable environment variable instead"
			message shouldNotContain "should-be-env-var"
		}
	}

	test("loadFromString refuses a keystore password in any other block as an unknown field") {
		val cases = listOf(
			"listen" to "keystorePassword",
			"listen" to "signingKeystorePassword",
			"operations" to "privateKeyPassword",
			"tls:\n  keystorePath: /tmp/ks.p12" to "signingKeystorePassword",
		)
		for ((block, field) in cases) {
			val yaml = if (":" in block) "$block\n  $field: not-a-secret" else "$block:\n  $field: not-a-secret"

			val message = shouldThrow<ConfigLoadException> { loader.loadFromString(yaml) }.message.shouldNotBeNull()

			message shouldContain
				Regex("holds an unknown key at line \\d+, column 3, in ${block.substringBefore(':')}\\.")
			message shouldNotContain "environment variable"
		}
	}

	test("loadFromString binds the outboundProxy block, and leaves it out when server.yml has none") {
		val config = loader.loadFromString(
			"""
			outboundProxy:
			  host: proxy.example
			  port: 3128
			  username: alice
			  bypassHosts: [localhost, "*.intra.example"]
			""".trimIndent(),
		)

		config.outboundProxy shouldBe OutboundProxyConfig(
			host = "proxy.example",
			port = 3128,
			username = "alice",
			bypassHosts = listOf("localhost", "*.intra.example"),
		)
		loader.loadFromString("development: false").outboundProxy.shouldBeNull()
	}

	test("loadFromString rejects a password in the outboundProxy block, naming its variable instead") {
		val ex = shouldThrow<Exception> {
			loader.loadFromString(
				"""
				outboundProxy:
				  host: proxy.example
				  port: 3128
				  username: alice
				  password: "should-be-env-var"
				""".trimIndent(),
			)
		}

		val message = ex.message.shouldNotBeNull()
		message shouldContain "outboundProxy.password cannot be set in YAML. Set the OMNISIGN_PROXY_PASSWORD"
		message shouldNotContain "should-be-env-var"
	}

	test("loadFromString refuses a password outside the outboundProxy block as an unknown field") {
		val ex = shouldThrow<Exception> {
			loader.loadFromString(
				"""
				listen:
				  host: 127.0.0.1
				  password: "not-a-proxy-password"
				""".trimIndent(),
			)
		}

		val message = ex.message.shouldNotBeNull()
		message shouldContain "holds an unknown key at line 3, column 3, in listen."
		message shouldNotContain "OMNISIGN_PROXY_PASSWORD"
	}

	test("load rejects YAML that tries to set auth.session.secret (must use env var)") {
		val yaml = """
			auth:
			  session:
			    secret: "should-be-env-var"
		""".trimIndent()

		val tmpFile = File.createTempFile("server-session-secret-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText(yaml)

		val ex = shouldThrow<Exception> { loader.load(tmpFile.absolutePath) }
		ex.message.shouldNotBeNull()
		ex.message!! shouldContain "OMNISIGN_JWT_SECRET"
	}

	test("load rejects YAML that tries to set OIDC clientSecret (must use env var)") {
		val yaml = """
			auth:
			  providers:
			    - type: oidc
			      name: google
			      preset: GOOGLE
			      clientId: "id"
			      clientSecret: "should-be-env-var"
			      allowedEmailDomains: ["*"]
		""".trimIndent()

		val tmpFile = File.createTempFile("server-client-secret-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText(yaml)

		val ex = shouldThrow<Exception> { loader.load(tmpFile.absolutePath) }
		ex.message.shouldNotBeNull()
		ex.message!! shouldContain "OMNISIGN_OIDC_"
	}

	test("load fails fast on an unknown top-level YAML property") {
		val yaml = """
			development: false
			unknownField: "ignored"
		""".trimIndent()

		val tmpFile = File.createTempFile("server-unknown-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText(yaml)

		val ex = shouldThrow<ConfigLoadException> {
			loader.load(tmpFile.absolutePath)
		}
		ex.message.shouldNotBeNull() shouldContain "${tmpFile.absolutePath} holds an unknown key at " +
			"line 2, column 1. The keys accepted there are "
	}

	test("load fails fast on a typo of a security-critical key (auth.enable vs auth.enabled)") {
		val yaml = """
			auth:
			  enable: true
		""".trimIndent()

		val tmpFile = File.createTempFile("server-auth-typo-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText(yaml)

		val ex = shouldThrow<ConfigLoadException> {
			loader.load(tmpFile.absolutePath)
		}
		ex.message.shouldNotBeNull() shouldContain "holds an unknown key at line 2, column 3, in auth. The keys " +
			"accepted there are allowedRedirectUris, enabled, oauthStateSecret, providers, session."
	}

	test("load returns Kotlin defaults when called with no path and no CWD server.yml exists") {
		val unconfigured = ServerConfigLoader(processEnvironment = { null }, workingDirectory = tempdir())
		val config = unconfigured.load()
		config.listen.host shouldBe "127.0.0.1"
		config.listen.port shouldBe 18080
		config.development.shouldBeFalse()
		config.cors.shouldBeNull()
		config.tls.shouldBeNull()
		config.proxy.shouldBeNull()
		config.auth.shouldBeNull()
		config.operations.allowed shouldContainExactlyInAnyOrder setOf(AllowedOperation.VALIDATE)
		config.operations.certificateAliases.shouldBeNull()
	}

	test("load takes the path it is given, then the file OMNISIGN_SERVER_CONFIG names, then the CWD server.yml") {
		val directory = tempdir()
		directory.resolve("server.yml").writeText("listen:\n  port: 18083")
		val named = tempdir().resolve("named.yml").apply { writeText("listen:\n  port: 18082") }
		val given = tempdir().resolve("given.yml").apply { writeText("listen:\n  port: 18081") }
		val environment = mapOf("OMNISIGN_SERVER_CONFIG" to named.path)
		val configured = ServerConfigLoader(processEnvironment = environment::get, workingDirectory = directory)
		val variableUnset = ServerConfigLoader(processEnvironment = { null }, workingDirectory = directory)

		configured.load(given.path).listen.port shouldBe 18081
		configured.load().listen.port shouldBe 18082
		variableUnset.load().listen.port shouldBe 18083
	}

	test("load parses operations.allowed including SIGN") {
		val yaml = """
			operations:
			  allowed:
			    - SIGN
			    - VALIDATE
			    - TIMESTAMP
			  certificateAliases:
			    - "university-seal"
			  signingKeystorePath: "/etc/omnisign/signing.p12"
		""".trimIndent()

		val tmpFile = File.createTempFile("server-ops-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText(yaml)

		val config = loader.load(tmpFile.absolutePath)
		config.operations.allowed shouldContainExactlyInAnyOrder
				setOf(AllowedOperation.SIGN, AllowedOperation.VALIDATE, AllowedOperation.TIMESTAMP)
		config.operations.certificateAliases.shouldNotBeNull()
		config.operations.certificateAliases shouldBe listOf("university-seal")
		config.operations.signingKeystorePath shouldBe "/etc/omnisign/signing.p12"
	}

	test("load parses auth.allowedRedirectUris") {
		val yaml = """
			auth:
			  allowedRedirectUris:
			    - "https://omnisign.example.com/"
			    - "http://localhost:8080/"
		""".trimIndent()

		val config = loader.loadFromString(yaml)
		config.auth.shouldNotBeNull()
		config.auth.allowedRedirectUris shouldBe listOf("https://omnisign.example.com/", "http://localhost:8080/")
	}

	test("auth.allowedRedirectUris defaults to empty when omitted") {
		val config = loader.loadFromString("auth:\n  enabled: true")
		config.auth.shouldNotBeNull()
		config.auth.allowedRedirectUris shouldBe emptyList()
	}

	test("load parses cors.allowCredentials") {
		val yaml = """
			cors:
			  allowedOrigins:
			    - "https://omnisign.example.com"
			  allowCredentials: true
		""".trimIndent()

		val config = loader.loadFromString(yaml)
		config.cors.shouldNotBeNull()
		config.cors.allowCredentials.shouldBeTrue()
	}

	test("cors.allowCredentials defaults to false when omitted") {
		val yaml = """
			cors:
			  allowedOrigins:
			    - "https://omnisign.example.com"
		""".trimIndent()

		val config = loader.loadFromString(yaml)
		config.cors.shouldNotBeNull()
		config.cors.allowCredentials.shouldBeFalse()
	}

	test("load parses an explicit empty operations.allowed as an empty set") {
		val yaml = """
			operations:
			  allowed: []
		""".trimIndent()

		val config = loader.loadFromString(yaml)
		config.operations.allowed.shouldBeEmpty()
	}

	test("load parses rateLimiting zone overrides") {
		val yaml = """
			rateLimiting:
			  auth:
			    limit: 5
			    refillPeriodSeconds: 30
			  api:
			    limit: 500
			    refillPeriodSeconds: 120
		""".trimIndent()

		val tmpFile = File.createTempFile("server-rl-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText(yaml)

		val config = loader.load(tmpFile.absolutePath)
		config.rateLimiting.shouldNotBeNull()
		config.rateLimiting.auth.limit shouldBe 5
		config.rateLimiting.auth.refillPeriodSeconds shouldBe 30L
		config.rateLimiting.api.limit shouldBe 500
		config.rateLimiting.api.refillPeriodSeconds shouldBe 120L
	}

	test("rateLimiting is null when not specified") {
		val yaml = "development: false"

		val tmpFile = File.createTempFile("server-nrl-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText(yaml)

		val config = loader.load(tmpFile.absolutePath)
		config.rateLimiting.shouldBeNull()
	}

	test("load parses the documentRequests block, and gives one client half of a total set alone") {
		val limits = mapOf(
			"documentRequests:\n  total: 400\n  perClient: 40" to DocumentRequestsConfig(total = 400, perClient = 40),
			"documentRequests:\n  total: 30" to DocumentRequestsConfig(total = 30, perClient = 15),
			"documentRequests:\n  perClient: 10" to DocumentRequestsConfig(total = 100, perClient = 10),
			"development: false" to DocumentRequestsConfig(total = 100, perClient = 50),
		)
		for ((yaml, expected) in limits) {
			val tmpFile = File.createTempFile("server-dr-", ".yml")
			tmpFile.deleteOnExit()
			tmpFile.writeText(yaml)

			loader.load(tmpFile.absolutePath).documentRequests shouldBe expected
		}
	}

	test("load parses hsts block nested under tls") {
		val yaml = """
			tls:
			  keystorePath: "/tmp/ks.p12"
			  hsts:
			    maxAgeSeconds: 600
			    includeSubDomains: false
			    preload: true
		""".trimIndent()

		val tmpFile = File.createTempFile("server-hsts-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText(yaml)

		val config = loader.load(tmpFile.absolutePath)
		config.tls.shouldNotBeNull()
		config.tls.hsts.shouldNotBeNull()
		config.tls.hsts.maxAgeSeconds shouldBe 600L
		config.tls.hsts.includeSubDomains.shouldBeFalse()
		config.tls.hsts.preload.shouldBeTrue()
	}

	test("hsts defaults are applied when only the hsts block is present under tls") {
		val yaml = """
			tls:
			  keystorePath: "/tmp/ks.p12"
			  hsts: {}
		""".trimIndent()

		val tmpFile = File.createTempFile("server-hsts-defaults-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText(yaml)

		val config = loader.load(tmpFile.absolutePath)
		config.tls.shouldNotBeNull()
		config.tls.hsts.shouldNotBeNull()
		config.tls.hsts.maxAgeSeconds shouldBe 31_536_000L
		config.tls.hsts.includeSubDomains.shouldBeTrue()
		config.tls.hsts.preload.shouldBeFalse()
	}

	test("hsts is null when tls block has no hsts entry") {
		val yaml = """
			tls:
			  keystorePath: "/tmp/ks.p12"
		""".trimIndent()

		val tmpFile = File.createTempFile("server-nhsts-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText(yaml)

		val config = loader.load(tmpFile.absolutePath)
		config.tls.shouldNotBeNull()
		config.tls.hsts.shouldBeNull()
	}

	test("load parses tls.enabledProtocols, and offers TLS 1.3 and TLS 1.2 when it is omitted") {
		val limited = loader.loadFromString("tls:\n  keystorePath: \"/tmp/ks.p12\"\n  enabledProtocols: [TLSv1.3]")
		limited.tls.shouldNotBeNull().enabledProtocols shouldBe listOf("TLSv1.3")

		val omitted = loader.loadFromString("tls:\n  keystorePath: \"/tmp/ks.p12\"")
		omitted.tls.shouldNotBeNull().enabledProtocols shouldBe listOf("TLSv1.3", "TLSv1.2")
	}

	test("load reads a tilde as no secret rather than as the one-character secret ~") {
		val config = loader.loadFromString("auth:\n  oauthStateSecret: ~")
		config.auth.shouldNotBeNull().oauthStateSecret.shouldBeNull()
	}

	test("the loader's mapper refuses to write a loaded secret back out") {
		val config = loader.loadFromString("auth:\n  oauthStateSecret: hunter2")
		val ex = shouldThrow<DatabindException> { loader.mapper.writeValueAsString(config) }
		ex.message.shouldNotBeNull() shouldContain "Sensitive<T> must not be serialized"
		ex.message.shouldNotBeNull() shouldContain "[\"oauthStateSecret\"]"
		ex.message.shouldNotBeNull() shouldNotContain "hunter2"
	}

	test("load reads a tilde as no value in a string field") {
		loader.loadFromString("organizationName: ~").organizationName.shouldBeNull()
	}

	test("load keeps a YAML 1.1 boolean word as text in a string field") {
		loader.loadFromString("organizationName: no").organizationName shouldBe "no"
	}

	test("load refuses a null port instead of binding a random one") {
		for (value in listOf("~", "null", "")) {
			shouldThrow<ConfigLoadException> { loader.loadFromString("listen:\n  port: $value") }
		}
	}

	test("load refuses a null for a boolean instead of reading it as false") {
		shouldThrow<ConfigLoadException> { loader.loadFromString("development: ~") }
	}

	test("load refuses the YAML 1.1 words for a boolean") {
		for (word in listOf("yes", "no", "on", "off")) {
			shouldThrow<ConfigLoadException> { loader.loadFromString("development: $word") }
		}
	}

	test("load refuses a null among the allowed operations") {
		shouldThrow<ConfigLoadException> { loader.loadFromString("operations:\n  allowed: [SIGN, ~]") }
	}

	test("load refuses a second YAML document instead of ignoring it") {
		shouldThrow<ConfigLoadException> { loader.loadFromString("development: true\n---\ndevelopment: false") }
	}

	test("load refuses a block given twice instead of letting the second replace the first") {
		val yaml = """
			auth:
			  enabled: true
			development: true
			auth:
			  allowedRedirectUris: ["https://sign.example.org/"]
		""".trimIndent()

		val tmpFile = File.createTempFile("server-repeated-block-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText(yaml)

		val ex = shouldThrow<ConfigLoadException> { loader.load(tmpFile.absolutePath) }
		ex.message.shouldNotBeNull() shouldContain "holds a key twice in one block, at line 1, column 1 and at line " +
			"4, column 1."
	}

	test("loadFromString refuses a key given twice inside a block") {
		val ex = shouldThrow<ConfigLoadException> {
			loader.loadFromString("listen:\n  port: 18080\n  port: 8443")
		}
		ex.message.shouldNotBeNull() shouldContain "holds a key twice in one block, at line 2, column 3 and at " +
			"line 3, column 3."
	}

	test("loadFromString refuses a key given twice inside an item of a list") {
		val ex = shouldThrow<ConfigLoadException> {
			loader.loadFromString("auth:\n  providers:\n    - type: oidc\n      name: g\n      name: h")
		}
		ex.message.shouldNotBeNull() shouldContain "holds a key twice in one block, at line 4, column 7 and at " +
			"line 5, column 7."
	}

	test("load names the supported SSO provider types for an unknown type") {
		val ex = shouldThrow<ConfigLoadException> {
			loader.loadFromString("auth:\n  providers:\n    - type: saml\n      name: g")
		}
		ex.message.shouldNotBeNull() shouldContain "auth.providers[0] at line 3, column 7: Unknown SSO provider type. " +
			"Supported values: oidc"
		ex.message.shouldNotBeNull() shouldNotContain "saml"
	}

	test("load names the supported SSO provider types when the type is not a scalar") {
		for (type in listOf("{a: 1}", "[a]", "~")) {
			val ex = shouldThrow<ConfigLoadException> {
				loader.loadFromString("auth:\n  providers:\n    - type: $type\n      name: g")
			}
			ex.message.shouldNotBeNull() shouldContain "Supported values: oidc"
		}
	}

	test("load reports a provider without a type") {
		val ex = shouldThrow<ConfigLoadException> {
			loader.loadFromString("auth:\n  providers:\n    - name: g")
		}
		ex.message.shouldNotBeNull() shouldContain "missing the required 'type' field"
	}

	test("load parses aia.allowPrivateAddresses") {
		loader.loadFromString("aia:\n  allowPrivateAddresses: true").aia.allowPrivateAddresses.shouldBeTrue()
	}

	test("aia.allowPrivateAddresses defaults to false, with an empty aia block or none") {
		loader.loadFromString("aia: {}").aia.allowPrivateAddresses.shouldBeFalse()
		loader.loadFromString("development: false").aia.allowPrivateAddresses.shouldBeFalse()
	}

	test("load fails fast on a typo in the aia block") {
		shouldThrow<ConfigLoadException> {
			loader.loadFromString("aia:\n  allowPrivateAddress: true")
		}
	}

	test("a document that holds no configuration fails with a message saying so") {
		for (yaml in listOf("", "\n", "# only a comment\n", "---\n", "~", "null", "--- ~\n")) {
			val message = shouldThrow<IllegalArgumentException> { loader.loadFromString(yaml) }.message
			message.shouldNotBeNull()
			message shouldContain "The YAML document holds no configuration"
		}
	}

	test("load refuses a YAML alias, which it would read as its anchor's name, naming the file and where it stands") {
		val file = File.createTempFile("server-alias-", ".yml")
		file.deleteOnExit()
		file.writeText("listen:\n  host: &bind 127.0.0.1\nproxy:\n  enabled: true\n  trusted: [*bind]\n")

		val message = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }.message

		message.shouldNotBeNull()
		message shouldContain
			"The server configuration file ${file.absolutePath} uses a YAML alias at line 5, column 13."
	}

	test("load reads a file that starts with a byte order mark, which the YAML parser skips") {
		val tmpFile = File.createTempFile("server-byte-order-mark-", ".yml")
		tmpFile.deleteOnExit()
		tmpFile.writeText("${Char(0xFEFF)}listen:\n  port: 18090\ndevelopment: true\n")

		val config = loader.load(tmpFile.absolutePath)

		config.listen.port shouldBe 18090
		config.development.shouldBeTrue()
	}

	test("an anchor that no alias refers to reads as the value it marks") {
		val config = loader.loadFromString("listen: &listen\n  host: &host 0.0.0.0\n  port: 18090\n")

		config.listen.host shouldBe "0.0.0.0"
		config.listen.port shouldBe 18090
	}

	test("a config file that holds no configuration fails rather than start on the defaults, naming the file") {
		val file = File.createTempFile("server-empty-", ".yml")
		file.deleteOnExit()
		file.writeText("# nothing configured yet\n")

		val message = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }.message

		message.shouldNotBeNull()
		message shouldContain "The server configuration file ${file.absolutePath} holds no configuration"
		message shouldContain "server.example.yml"
	}
})



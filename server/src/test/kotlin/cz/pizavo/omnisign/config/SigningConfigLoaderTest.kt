package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.maps.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import tools.jackson.databind.DatabindException
import java.io.File

/**
 * Verifies [SigningConfigLoader] parsing, env-var substitution, profile-source folding
 * (inline / files / directories), and the fail-fast contract on misconfiguration, a key given
 * twice in one mapping of the policy or of a profile file and a YAML alias in either among it.
 *
 * YAML fixtures are written column-aligned at the left margin so their literal indentation
 * is the YAML structure, independent of the surrounding Kotlin indentation.
 */
class SigningConfigLoaderTest : FunSpec({

	val loader = SigningConfigLoader()

	/** A new empty directory for the files of a policy, deleted after the spec. */
	fun newDir(): File = tempdir("signing-loader-test-")

	/** Write [content] to the file [name] below this directory, creating the directories on its way. */
	fun File.put(name: String, content: String): File =
		resolve(name).apply { parentFile.mkdirs(); writeText(content) }

	test("load(null) returns built-in defaults with no profiles") {
		val config = loader.load(null)
		config.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA256
		config.profiles.shouldBeEmpty()
	}

	test("load parses global overrides and inline profiles keyed by name") {
		val dir = newDir()
		val file = dir.put("signing.yml", """
global:
  defaultHashAlgorithm: SHA512
profiles:
  inline:
    - name: fast
      hashAlgorithm: SHA256
    - name: archival
      signatureLevel: PADES_BASELINE_LTA
""")
		val config = loader.load(file.absolutePath)
		config.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
		config.profiles.keys shouldContainExactlyInAnyOrder setOf("fast", "archival")
		config.profiles.getValue("fast").hashAlgorithm shouldBe HashAlgorithm.SHA256
		config.profiles.getValue("archival").signatureLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
	}

	test("load rejects a profile explicitly configured with PADES_BASELINE_T") {
		val dir = newDir()
		val file = dir.put("signing.yml", """
profiles:
  inline:
    - name: timestamped
      signatureLevel: PADES_BASELINE_T
""")
		val message = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }.message
		message.shouldNotBeNull()
		message shouldContain "PADES_BASELINE_T"
		message shouldContain "timestamped"
	}

	test("load rejects a global default of PADES_BASELINE_T") {
		val dir = newDir()
		val file = dir.put("signing.yml", """
global:
  defaultSignatureLevel: PADES_BASELINE_T
""")
		val message = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }.message
		message.shouldNotBeNull()
		message shouldContain "PADES_BASELINE_T"
	}

	test("load resolves a profile file referenced by a relative path") {
		val dir = newDir()
		dir.put("profiles/archival.yml", "name: archival\nsignatureLevel: PADES_BASELINE_LTA\n")
		val file = dir.put("signing.yml", """
profiles:
  files:
    - profiles/archival.yml
""")
		val config = loader.load(file.absolutePath)
		config.profiles.keys shouldContainExactlyInAnyOrder setOf("archival")
		config.profiles.getValue("archival").signatureLevel shouldBe SignatureLevel.PADES_BASELINE_LTA
	}

	test("load scans directories recursively and skips hidden entries") {
		val dir = newDir()
		dir.put("p/a.yml", "name: a\n")
		dir.put("p/nested/b.yaml", "name: b\n")
		dir.put("p/.hidden/c.yml", "name: c\n")
		dir.put("p/.skip.yml", "name: d\n")
		val file = dir.put("signing.yml", """
profiles:
  directories:
    - p
""")
		val config = loader.load(file.absolutePath)
		config.profiles.keys shouldContainExactlyInAnyOrder setOf("a", "b")
	}

	test("load fails fast on a duplicate profile name across sources") {
		val dir = newDir()
		dir.put("p/dup.yml", "name: shared\n")
		val file = dir.put("signing.yml", """
profiles:
  inline:
    - name: shared
  directories:
    - p
""")
		val ex = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }
		ex.message.shouldNotBeNull()
		ex.message!! shouldContain "Duplicate profile name 'shared'"
	}

	test("load fails fast on an unknown top-level key") {
		val dir = newDir()
		val file = dir.put("signing.yml", """
global:
  defaultHashAlgorithm: SHA256
bogusKey: true
""")
		val ex = shouldThrow<ConfigLoadException> { loader.load(file.absolutePath) }
		ex.message.shouldNotBeNull() shouldContain "holds an unknown key at line 4, column 1."
	}

	test("load rejects an excluded AppConfig field (activeProfile)") {
		val dir = newDir()
		val file = dir.put("signing.yml", "activeProfile: fast\n")
		val ex = shouldThrow<ConfigLoadException> { loader.load(file.absolutePath) }
		ex.message.shouldNotBeNull() shouldContain "holds an unknown key at line 1, column 1."
	}

	test("load throws when the configured signing file is missing") {
		val ex = shouldThrow<IllegalArgumentException> {
			loader.load(File(newDir(), "absent.yml").absolutePath)
		}
		ex.message.shouldNotBeNull()
		ex.message!! shouldContain "does not exist"
	}

	test("load throws when a referenced profile file is missing") {
		val dir = newDir()
		val file = dir.put("signing.yml", """
profiles:
  files:
    - profiles/ghost.yml
""")
		val ex = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }
		ex.message.shouldNotBeNull()
		ex.message!! shouldContain "ghost.yml"
	}

	test("load parses a .json signing file") {
		val dir = newDir()
		val file = dir.put(
			"signing.json",
			"""{ "global": { "defaultHashAlgorithm": "SHA512" }, "profiles": { "inline": [ { "name": "fast" } ] } }""",
		)
		val config = loader.load(file.absolutePath)
		config.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA512
		config.profiles.keys shouldContainExactlyInAnyOrder setOf("fast")
	}

	test("load reads a policy and profile files that start with a byte order mark, in JSON and in YAML") {
		val mark = Char(0xFEFF)
		val dir = newDir()
		dir.put("p/a.json", """$mark{ "name": "from-json", "hashAlgorithm": "SHA384" }""")
		dir.put("p/b.yml", "${mark}name: from-yaml\nhashAlgorithm: SHA512\n")
		val policies = listOf(
			dir.put(
				"signing.json",
				"""$mark{ "global": { "ocsp": { "timeout": 60000 } }, """ +
					""""profiles": { "files": ["p/a.json", "p/b.yml"] } }""",
			),
			dir.put(
				"signing.yml",
				"${mark}global:\n  ocsp:\n    timeout: 60000\nprofiles:\n  files: [p/a.json, p/b.yml]\n",
			),
		)
		for (file in policies) {
			val config = loader.load(file.absolutePath)

			config.global.ocsp.timeout shouldBe 60000
			config.profiles.mapValues { it.value.hashAlgorithm } shouldBe
				mapOf("from-json" to HashAlgorithm.SHA384, "from-yaml" to HashAlgorithm.SHA512)
		}
	}

	test("load expands an environment variable in a scalar value") {
		val ref = "\${OMNISIGN_OCSP_TIMEOUT}"
		val envLoader = SigningConfigLoader { if (it == "OMNISIGN_OCSP_TIMEOUT") "60000" else null }
		val dir = newDir()
		val file = dir.put("signing.yml", """
global:
  ocsp:
    timeout: "$ref"
""")
		envLoader.load(file.absolutePath).global.ocsp.timeout shouldBe 60000
	}

	test("load reads the TSA password from the environment via password") {
		val ref = "\${OMNISIGN_TSA_PASSWORD}"
		val envLoader = SigningConfigLoader { if (it == "OMNISIGN_TSA_PASSWORD") "s3cr3t" else null }
		val dir = newDir()
		val file = dir.put("signing.yml", """
global:
  timestampServer:
    url: "http://tsa.example.org/tsr"
    username: "omnisign"
    password: "$ref"
""")
		val ts = envLoader.load(file.absolutePath).global.timestampServer
		ts.shouldNotBeNull()
		ts.runtimePassword?.value shouldBe "s3cr3t"
	}

	test("load fails fast when a referenced environment variable is unset") {
		val ref = "\${OMNISIGN_MISSING}"
		val envLoader = SigningConfigLoader { null }
		val dir = newDir()
		val file = dir.put("signing.yml", """
global:
  ocsp:
    timeout: "$ref"
""")
		val ex = shouldThrow<IllegalStateException> { envLoader.load(file.absolutePath) }
		ex.message.shouldNotBeNull()
		ex.message!! shouldContain "OMNISIGN_MISSING"
	}

	test("load rejects the OS-keyring credentialKey on the server, in the global scope and in a profile") {
		val scopes = mapOf(
			"global" to """
global:
  timestampServer:
    url: "http://tsa.example.org/tsr"
    credentialKey: "omnisign"
""",
			"profile 'archival'" to """
global:
  timestampServer:
    url: "http://tsa.example.org/tsr"
profiles:
  inline:
    - name: archival
      timestampServer:
        url: "http://tsa.example.org/tsr"
        credentialKey: "omnisign"
""",
		)
		scopes.forEach { (scope, policy) ->
			withClue(scope) {
				val file = newDir().put("signing.yml", policy)
				val ex = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }
				ex.message shouldBe "timestampServer.credentialKey (OS keyring lookup) is not supported on the " +
					"server ($scope). Supply the TSA password from the environment via " +
					"password: \"\${ENV_VAR}\" instead."
			}
		}
	}

	test("load rejects a global proxy, which server.yml sets as outboundProxy") {
		val dir = newDir()
		val file = dir.put("signing.yml", """
global:
  proxy:
    host: "proxy.example"
    port: 3128
""")
		val ex = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }
		ex.message shouldBe "global.proxy cannot be set in signing.yml. Set the proxy of the server's online " +
			"requests in the outboundProxy block of server.yml, and its password in OMNISIGN_PROXY_PASSWORD."
	}

	test("does not expand environment variables inside comments") {
		val ref = "\${OMNISIGN_UNSET_IN_COMMENT}"
		val dir = newDir()
		val file = dir.put("signing.yml", """
global:
  defaultHashAlgorithm: SHA256
# password: "$ref"
""")
		loader.load(file.absolutePath).global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA256
	}

	test("the shipped signing.example.yml parses with its uncommented defaults") {
		val text = checkNotNull(
			SigningConfigLoaderTest::class.java.getResource("/signing.example.yml"),
		) { "signing.example.yml not found on the test classpath" }.readText()
		val file = newDir().put("signing.yml", text)
		val config = loader.load(file.absolutePath)
		config.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA256
		config.profiles.keys shouldContainExactlyInAnyOrder setOf("fast", "archival")
	}

	test("load refuses a YAML alias, which it would read as its anchor's name, naming the file and where it stands") {
		val file = newDir().put("signing.yml", """
global:
  timestampServer: &tsa
    url: "http://tsa.example.org/tsr"
profiles:
  inline:
    - name: archival
      timestampServer: *tsa
""")
		val message = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }.message

		message.shouldNotBeNull()
		message shouldContain "signingConfigFile '${file.absolutePath}' uses a YAML alias at line 8, column 24."
	}

	test("load refuses a YAML alias in a profile file, naming that file") {
		val dir = newDir()
		dir.put("profiles/archival.yml", "name: &name archival\ndescription: *name\n")
		val file = dir.put("signing.yml", """
profiles:
  files:
    - profiles/archival.yml
""")
		val message = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }.message

		message.shouldNotBeNull()
		message shouldStartWith "Profile file '"
		message shouldContain "archival.yml' uses a YAML alias at line 2, column 14."
	}

	test("load reads a tilde TSA password as no password rather than the password ~") {
		val file = newDir().put("signing.yml", """
global:
  timestampServer:
    url: "http://tsa.example.org/tsr"
    password: ~
""")
		val ts = loader.load(file.absolutePath).global.timestampServer
		ts.shouldNotBeNull()
		ts.runtimePassword.shouldBeNull()
	}

	test("load keeps a quoted tilde TSA password as text") {
		val file = newDir().put("signing.yml", """
global:
  timestampServer:
    url: "http://tsa.example.org/tsr"
    password: "~"
""")
		val ts = loader.load(file.absolutePath).global.timestampServer
		ts.shouldNotBeNull()
		ts.runtimePassword?.value shouldBe "~"
	}

	test("load refuses a tilde for the required TSA url") {
		val file = newDir().put("signing.yml", """
global:
  timestampServer:
    url: ~
""")
		shouldThrow<ConfigLoadException> { loader.load(file.absolutePath) }
	}

	test("load refuses a null timeout instead of reading it as zero") {
		val file = newDir().put("signing.yml", """
global:
  ocsp:
    timeout: ~
""")
		shouldThrow<ConfigLoadException> { loader.load(file.absolutePath) }
	}

	test("load refuses a null among the disabled algorithms") {
		val file = newDir().put("signing.yml", """
global:
  disabledHashAlgorithms: [SHA256, ~]
""")
		shouldThrow<ConfigLoadException> { loader.load(file.absolutePath) }
	}

	test("load refuses a second YAML document instead of ignoring it") {
		val file = newDir().put("signing.yml", """
global: {}
---
profiles: {}
""")
		shouldThrow<ConfigLoadException> { loader.load(file.absolutePath) }
	}

	test("load refuses content after a JSON document instead of ignoring it") {
		val file = newDir().put("signing.json", "{}{}")
		shouldThrow<ConfigLoadException> { loader.load(file.absolutePath) }
	}

	test("load refuses a block given twice instead of letting the second replace the first") {
		val file = newDir().put("signing.yml", """
global:
  defaultHashAlgorithm: SHA256
global:
  defaultHashAlgorithm: SHA512
""")
		val ex = shouldThrow<ConfigLoadException> { loader.load(file.absolutePath) }
		ex.message.shouldNotBeNull() shouldContain "a key twice in one block, at line 2, column 1 and at " +
			"line 4, column 1."
	}

	test("load refuses a key given twice in a JSON signing file") {
		val file = newDir().put("signing.json", """{"global": {"defaultHashAlgorithm": "SHA256", "defaultHashAlgorithm": "SHA512"}}""")
		val ex = shouldThrow<ConfigLoadException> { loader.load(file.absolutePath) }
		ex.message.shouldNotBeNull() shouldContain "a key twice in one block, at line 1, column 13 and at " +
			"line 1, column 47."
	}

	test("load refuses a key given twice in a profile file found in a directory") {
		val dir = newDir()
		dir.put("p/a.yml", "name: a\nhashAlgorithm: SHA256\nhashAlgorithm: SHA512\n")
		val file = dir.put("signing.yml", """
profiles:
  directories:
    - p
""")
		val ex = shouldThrow<ConfigLoadException> { loader.load(file.absolutePath) }
		ex.message.shouldNotBeNull() shouldContain "a key twice in one block, at line "
	}

	test("load refuses a global algorithm date that is not in the form YYYY-MM-DD, naming the field") {
		val file = newDir().put("signing.yml", """
global:
  validation:
    algorithmConstraints:
      policyUpdateDate: "2026-02-01"
      expirationDateOverrides:
        SHA512: "2035-01-01"
        "RSA:1900": "31.12.2030"
""")
		val message = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }.message
		message shouldBe "The algorithm constraint expirationDateOverrides.RSA:1900 holds '31.12.2030', " +
			"which is not a date in the form YYYY-MM-DD, such as 2027-12-31"
	}

	test("load refuses a profile's update date that is not in the form YYYY-MM-DD, naming the profile and the field") {
		val dir = newDir()
		dir.put("p/archival.yml", """
name: archival
validation:
  algorithmConstraints:
    policyUpdateDate: "2026"
""")
		val file = dir.put("signing.yml", """
profiles:
  inline:
    - name: fast
      validation:
        algorithmConstraints:
          expirationDateOverrides:
            SHA256: "2040-01-01"
  files:
    - p/archival.yml
""")
		val message = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }.message
		message shouldBe "The algorithm constraint policyUpdateDate of profile 'archival' holds '2026', " +
			"which is not a date in the form YYYY-MM-DD, such as 2027-12-31"
	}

	test("load takes algorithm dates in the form YYYY-MM-DD, globally and in a profile") {
		val file = newDir().put("signing.yml", """
global:
  validation:
    algorithmConstraints:
      policyUpdateDate: 2026-02-01
      expirationDateOverrides:
        "RSA:1900": "2030-12-31"
profiles:
  inline:
    - name: fast
      validation:
        algorithmConstraints:
          expirationDateOverrides:
            SHA256: "2040-01-01"
""")
		val config = loader.load(file.absolutePath)
		config.global.validation.algorithmConstraints.policyUpdateDate shouldBe "2026-02-01"
		config.global.validation.algorithmConstraints.expirationDateOverrides shouldBe mapOf("RSA:1900" to "2030-12-31")
		config.profiles.getValue("fast").validation?.algorithmConstraints?.expirationDateOverrides shouldBe
			mapOf("SHA256" to "2040-01-01")
	}

	test("load refuses a key given twice in a JSON profile file it names under files") {
		val dir = newDir()
		dir.put("p/a.json", """{"name": "a", "hashAlgorithm": "SHA256", "hashAlgorithm": "SHA512"}""")
		val file = dir.put("signing.yml", """
profiles:
  files:
    - p/a.json
""")
		val ex = shouldThrow<ConfigLoadException> { loader.load(file.absolutePath) }
		ex.message.shouldNotBeNull() shouldContain "a key twice in one block, at line "
	}

	test("neither mapper writes a TSA password back out") {
		val timestampServer = TimestampServerConfig(url = "https://tsa.example", runtimePassword = "hunter2".sensitive())
		for (mapper in listOf(SigningConfigLoader.yamlMapper, SigningConfigLoader.jsonMapper)) {
			val ex = shouldThrow<DatabindException> { mapper.writeValueAsString(timestampServer) }
			ex.message.shouldNotBeNull() shouldContain "Sensitive<T> must not be serialized"
			ex.message.shouldNotBeNull() shouldContain "[\"password\"]"
			ex.message.shouldNotBeNull() shouldNotContain "hunter2"
		}
	}

	test("a signing file that holds no configuration fails with a message naming it") {
		val documents = listOf(
			"signing.yml" to "",
			"signing.yml" to "# policy to come\n",
			"signing.yml" to "~",
			"signing.json" to "",
			"signing.json" to "null",
		)
		for ((name, content) in documents) {
			val file = newDir().put(name, content)

			val ex = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }

			ex.message.shouldNotBeNull()
			ex.message!! shouldContain "signingConfigFile '${file.absolutePath}' holds no configuration"
			ex.message!! shouldContain "remove signingConfigFile from server.yml"
		}
	}

	test("a profile file that holds no profile fails with a message naming it, from the files or a directory") {
		for (source in listOf("files:\n    - p/empty.yml", "directories:\n    - p")) {
			val dir = newDir()
			val profile = dir.put("p/empty.yml", "---\n")
			val file = dir.put("signing.yml", "profiles:\n  $source\n")

			val ex = shouldThrow<IllegalArgumentException> { loader.load(file.absolutePath) }

			ex.message.shouldNotBeNull()
			ex.message!! shouldContain "holds no profile"
			ex.message!! shouldContain profile.name
		}
	}
})

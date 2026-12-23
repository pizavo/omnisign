package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.domain.model.config.AppConfig
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import java.io.File

/**
 * Verifies that an error about `server.yml`, `signing.yml` or a profile file that cannot be parsed or
 * bound names the file and the place, and that nothing in the exception holds the secret in the file or
 * the one a placeholder stands for, not even where a mistake puts the secret in the place of a key: only
 * a key the configuration knows is named. The exception leaves `main`, so all of it ends up in the
 * server's log.
 */
class ConfigLoadErrorTest : FunSpec({

	val secret = "hunter2"

	val environment = { name: String -> secret.takeIf { name == "OMNISIGN_TSA_PASSWORD" } }

	val notRepeated = "What stands there is not repeated here, because it may be a secret."

	val yamlAdvice = "$notRepeated Check the indentation, the space after each colon, and the quotes, which a " +
		"value with special characters needs."

	val jsonAdvice = "$notRepeated Check the quotes, the commas and the brackets."

	val unknownAdvice = "$notRepeated The space after a colon may be missing, or the quotes around a value with a comma."

	val aliasAdvice = "Aliases, merge keys (<<: *name) among them, are not supported: write the value out wherever " +
		"it is needed. A value that is meant to start with * needs quotes around it."

	/** Return the message with which [load] refuses its file, once the secret is nowhere in the exception. */
	fun refusalOf(load: () -> Unit): String {
		val refusal = shouldThrow<IllegalArgumentException> { load() }
		refusal.cause.shouldBeNull()
		refusal.suppressed.toList().shouldBeEmpty()
		refusal.toString() shouldNotContain secret
		refusal.stackTraceToString() shouldNotContain secret
		return refusal.message.shouldNotBeNull()
	}

	/** Write [content] to a new file [name], below directories of its own. */
	fun newFile(name: String, content: String): File =
		tempdir("config-load-error-").resolve(name).apply { parentFile.mkdirs(); writeText(content) }

	/** The message with which [ServerConfigLoader] refuses [content], after the name of the file. */
	fun serverRefusal(content: String): String {
		val file = newFile("server.yml", content)
		val message = refusalOf { ServerConfigLoader(environment).load(file.absolutePath) }
		return message.removePrefix("The server configuration file ${file.absolutePath} ")
	}

	/** The message with which [SigningConfigLoader] refuses [content] in the file [name], after that name. */
	fun signingRefusal(name: String, content: String): String {
		val file = newFile(name, content)
		val message = refusalOf { SigningConfigLoader(environment).load(file.absolutePath) }
		return message.removePrefix("signingConfigFile '${file.absolutePath}' ")
	}

	/**
	 * The message with which [SigningConfigLoader] refuses [content] in the profile file [name], which
	 * `signing.yml` names under [source], after the name of that file.
	 */
	fun profileRefusal(name: String, content: String, source: String): String {
		val profile = newFile("p/$name", content)
		val policy = profile.parentFile.resolveSibling("signing.yml")
		policy.writeText("profiles:\n  $source: [${if (source == "files") "p/$name" else "p"}]\n")
		val message = refusalOf { SigningConfigLoader(environment).load(policy.absolutePath) }
		return message.substringAfter("Profile file '").substringAfter("$name' ")
	}

	/** Check that [refuse] answers each document of [cases] with the message beside it. */
	fun check(cases: Map<String, String>, refuse: (String) -> String) {
		for ((document, message) in cases) withClue(document) { refuse(document) shouldBe message }
	}

	test("a syntax error in server.yml names the place, and does not quote the line") {
		check(
			mapOf(
				"tls:\n  keystorePassword:hunter2\n  port: 18443\n" to
					"is not valid YAML at line 3, column 7. $yamlAdvice",
				"auth:\n  oauthStateSecret: \"hunter2\n  enabled: true\n" to
					"is not valid YAML at line 4, column 1, in what begins at line 2, column 21. $yamlAdvice",
				"auth:\n  oauthStateSecret: @hunter2\n" to
					"is not valid YAML at line 2, column 21. $yamlAdvice",
				"auth:\n  oauthStateSecret: hunter2: hunter2\n" to
					"is not valid YAML at line 2, column 28. $yamlAdvice",
				"auth:\n  oauthStateSecret: {hunter2\n" to
					"is not valid YAML at line 3, column 1, in what begins at line 2, column 21. $yamlAdvice",
				"auth:\n  oauthStateSecret: !!binary hunter2*\n" to
					"is not valid YAML at line 2, column 38. $yamlAdvice",
				"\"hunter2" to "is not valid YAML at line 1, column 9. $yamlAdvice",
				"{\"tls\": {\"keystorePassword\": \"hunter2}}" to
					"is not valid YAML at line 1, column 40. $yamlAdvice",
				"tls: {keyAlias: x, keystorePassword: x,hunter2\n" to
					"is not valid YAML at line 2, column 1, in what begins at line 1, column 6. " +
					yamlAdvice,
			),
			::serverRefusal,
		)
	}

	test("a value of server.yml that does not fit its key is not quoted, whether it stands in the file or not") {
		val placeholder = "\"\${OMNISIGN_TSA_PASSWORD}\""
		val block = "a block of keys, each followed by a colon and a space"
		check(
			mapOf(
				"development: true\ntls:\n  keystorePassword:hunter2\n" to
					"cannot be used, because the value of tls at line 2, column 1 is not $block. $notRepeated",
				"tls: $placeholder\n" to
					"cannot be used, because the value of tls at line 1, column 1 is not $block. $notRepeated",
				"listen:\n  port: $placeholder\n" to
					"cannot be used, because the value of listen.port at line 2, column 3 is not a whole number in " +
					"the range this key takes. $notRepeated",
				"maxFileSize: $placeholder\n" to
					"cannot be used, because the value of maxFileSize at line 1, column 1 is not a whole number in " +
					"the range this key takes. $notRepeated",
				"development: hunter2\n" to
					"cannot be used, because the value of development at line 1, column 1 is not true or false. " +
					notRepeated,
				"operations:\n  allowed:\n    - SIGN\n    - $placeholder\n" to
					"cannot be used, because the value of operations.allowed[1] at line 4, column 7 is not one of " +
					"SIGN, VALIDATE, TIMESTAMP. $notRepeated",
				"operations:\n  allowed: hunter2\n" to
					"cannot be used, because the value of operations.allowed at line 2, column 3 is not a list. " +
					notRepeated,
				"auth:\n  oauthStateSecret: {hunter2}\n" to
					"cannot be used, because the value of auth.oauthStateSecret at line 2, column 3 is not text. " +
					notRepeated,
				"auth:\n  oauthStateSecret: [hunter2]\n" to
					"cannot be used, because the value of auth.oauthStateSecret at line 2, column 3 is not text. " +
					notRepeated,
				"organizationName: {hunter2}\n" to
					"cannot be used, because the value of organizationName at line 1, column 1 is not text. " +
					notRepeated,
				"auth:\n  providers:\n    - type: $placeholder\n" to
					"cannot be used, see auth.providers[0] at line 3, column 7: Unknown SSO provider type. " +
					"Supported values: oidc",
				"hunter2" to "cannot be used, because the document at line 1, column 1 is not $block. $notRepeated",
				"{\"tls\": \"keystorePassword:hunter2\"}" to
					"cannot be used, because the value of tls at line 1, column 2 is not $block. $notRepeated",
			),
			::serverRefusal,
		)
	}

	test("a number of server.yml that is out of range is not quoted") {
		serverRefusal("listen:\n  port: 99999999999\n") shouldBe "cannot be used, because the value of listen.port " +
			"at line 2, column 3 is not a whole number in the range this key takes. $notRepeated"
	}

	test("an alias in server.yml is not quoted, since it can be a password without its quotes") {
		check(
			mapOf(
				"auth:\n  oauthStateSecret: *hunter2\n" to
					"uses a YAML alias at line 2, column 21. $aliasAdvice",
				"tls:\n  <<: *hunter2\n" to "uses a YAML alias at line 2, column 7. $aliasAdvice",
			),
			::serverRefusal,
		)
	}

	test("an unknown key of server.yml is not named, only its place, its block and the keys accepted there") {
		val accepted = "in listen. The keys accepted there are host, port. $unknownAdvice"
		check(
			mapOf(
				"listen: {hots: hunter2}\n" to "holds an unknown key at line 1, column 10, $accepted",
				"listen: {hunter2: 1}\n" to "holds an unknown key at line 1, column 10, $accepted",
				"listen: {hots:hunter2: hunter2}\n" to "holds an unknown key at line 1, column 10, $accepted",
				"listen: {hots:hunter2}\n" to "holds an unknown key at line 1, column 10, $accepted",
				"listen: {host: x,hunter2}\n" to "holds an unknown key at line 1, column 18, $accepted",
			),
			::serverRefusal,
		)
	}

	test("a part of a password the parser takes for a key is not named") {
		val accepted = "in global.timestampServer. The keys accepted there are credentialKey, hashAlgorithm, " +
			"password, timeout, url, username. $unknownAdvice"
		check(
			mapOf(
				"{url: x, password: a,hunter2:{b}}" to "holds an unknown key at line 2, column 41, $accepted",
				"{url: x, password: a,hunter2: b}" to "holds an unknown key at line 2, column 41, $accepted",
				"{url: x, password: a,hunter2:[b]}" to "holds an unknown key at line 2, column 41, $accepted",
				"\n    url: x\n    password: |\n      a\n    hunter2: b" to
					"holds an unknown key at line 6, column 5, $accepted",
				"{url: x, password: a,hunter2: b,hunter2: c}" to
					"holds a key twice in one block, at line 2, column 41 and at line 2, column 52. Merge the two, or " +
					"remove one.",
				"{url: x, password: a,hunter2: *b}" to "uses a YAML alias at line 2, column 50. $aliasAdvice",
				"{url: x, password: a,hunter2: @b}" to "is not valid YAML at line 2, column 50. $yamlAdvice",
			),
		) { signingRefusal("signing.yml", "global:\n  timestampServer: $it\n") }
		check(
			mapOf(
				"""{"global":{"timestampServer":{"url":"x","hunter2"}}}""" to
					"is not valid JSON at line 1, column 50. $jsonAdvice",
				"""{"global":{"timestampServer":{"url":"x","hunter2":}}}""" to
					"is not valid JSON at line 1, column 51. $jsonAdvice",
				"""{"global":{"timestampServer":{"url":"x","hunter2":1,"hunter2":2}}}""" to
					"holds a key twice in one block, at line 1, column 41 and at line 1, column 53. Merge the two, or " +
					"remove one.",
			),
		) { signingRefusal("signing.json", it) }
	}

	test("a key the file is free to choose is not named, only the key that holds it") {
		val provider = "auth:\n  providers:\n    - type: oidc\n      name: a\n      clientId: b\n" +
			"      allowedEmailDomains: [c]\n      requiredClaims:\n        "
		check(
			mapOf(
				"hunter2: {a: b}" to "cannot be used, because the value of a key in auth.providers[0].requiredClaims " +
					"at line 8, column 9 is not a list. $notRepeated",
				"hunter2: [{a: b}]" to "cannot be used, because the value of a key in " +
					"auth.providers[0].requiredClaims at line 8, column 19 is not text. $notRepeated",
			),
		) { serverRefusal("$provider$it\n") }
		signingRefusal(
			"signing.yml",
			"global:\n  validation:\n    algorithmConstraints:\n      expirationDateOverrides: {hunter2: [a]}\n",
		) shouldBe "cannot be used, because the value of a key in " +
			"global.validation.algorithmConstraints.expirationDateOverrides at line 4, column 33 is not text. " +
			notRepeated
	}

	test("an unknown key below a key the file is free to choose names neither") {
		val document = ConfigDocument(
			SigningConfigLoader.yamlMapper,
			"profiles:\n  $secret:\n    name: a\n    $secret: 1\n",
			"The document",
		)

		val message = refusalOf { document.bind(document.readTree().shouldNotBeNull(), AppConfig::class.java) }

		message shouldStartWith "The document holds an unknown key at line 4, column 5, in a key in profiles. The keys " +
			"accepted there are "
	}

	test("a second document in server.yml is not quoted, and neither is what a key given twice holds") {
		check(
			mapOf(
				"development: true\n---\norganizationName: hunter2\n" to
					"goes on after its end at line 3, column 1. It may hold one document only.",
				"auth:\n  oauthStateSecret: hunter2\n  oauthStateSecret: hunter2\n" to
					"holds a key twice in one block, at line 2, column 3 and at line 3, column 3. Merge the two, or " +
					"remove one.",
			),
			::serverRefusal,
		)
	}

	test("a value server.yml lacks is named by its key, at the block that has to hold it") {
		serverRefusal("development: true\ntls:\n  keyAlias: hunter2\n") shouldBe
			"has no value for tls.keystorePath at line 2, column 1, which needs one."
	}

	test("a syntax error in a YAML or JSON signing file names the place, and does not quote the line") {
		signingRefusal("signing.yml", "global:\n  timestampServer:\n    password: \"hunter2\n    timeout: 5\n") shouldBe
			"is not valid YAML at line 5, column 1, in what begins at line 3, column 15. $yamlAdvice"
		check(
			mapOf(
				"""{"global": {"timestampServer": {"password": hunter2}}}""" to
					"is not valid JSON at line 1, column 45. $jsonAdvice",
				"""{"global": {"timestampServer": {"password": "hunter2" "url"}}}""" to
					"is not valid JSON at line 1, column 55. $jsonAdvice",
				"hunter2" to "is not valid JSON at line 1, column 1. $jsonAdvice",
			),
		) { signingRefusal("signing.json", it) }
	}

	test("a value of a YAML or JSON signing file that does not fit its key is not quoted") {
		signingRefusal(
			"signing.yml",
			"global:\n  timestampServer:\n    url: x\n    password:hunter2\n",
		) shouldBe "is not valid YAML at line 5, column 1, in what begins at line 4, column 5. $yamlAdvice"
		signingRefusal(
			"signing.yml",
			"global:\n  timestampServer:\n    timeout: \"\${OMNISIGN_TSA_PASSWORD}\"\n",
		) shouldBe "cannot be used, because the value of global.timestampServer.timeout at line 3, column 5 is not a " +
			"whole number in the range this key takes. $notRepeated"
		check(
			mapOf(
				"""{"global": {"timestampServer": "hunter2"}}""" to
					"cannot be used, because the value of global.timestampServer at line 1, column 13 is not an " +
					"object. $notRepeated",
				"""{"global": {"defaultHashAlgorithm": "${'$'}{OMNISIGN_TSA_PASSWORD}"}}""" to
					"cannot be used, because the value of global.defaultHashAlgorithm at line 1, column 13 is not " +
					"one of SHA256, SHA384, SHA512, SHA3_256, SHA3_384, SHA3_512, WHIRLPOOL, RIPEMD160. $notRepeated",
				"""{"global": {"timestampServer": {"url": "x", "password": {"hunter2": 1}}}}""" to
					"cannot be used, because the value of global.timestampServer.password at line 1, column 45 is " +
					"not text. $notRepeated",
				"""{"global": {}, "global": {}, hunter2""" to
					"holds a key twice in one block, at line 1, column 2 and at line 1, column 16. Merge the two, or " +
					"remove one.",
			),
		) { signingRefusal("signing.json", it) }
	}

	test("an alias in a signing file is not quoted") {
		signingRefusal("signing.yml", "global:\n  timestampServer:\n    password: *hunter2\n") shouldBe
			"uses a YAML alias at line 3, column 15. $aliasAdvice"
	}

	test("an error about a profile file does not quote it, from the files in YAML and JSON and from a directory") {
		for ((name, source) in listOf("a.yml" to "files", "a.yml" to "directories")) {
			profileRefusal(name, "name: a\ntimestampServer:\n  password: *hunter2\n", source) shouldBe
				"uses a YAML alias at line 3, column 13. $aliasAdvice"
			profileRefusal(name, "name: a\ntimestampServer:\n  password: %hunter2\n", source) shouldBe
				"is not valid YAML at line 3, column 13. $yamlAdvice"
			profileRefusal(name, "name: a\nocsp: \"\${OMNISIGN_TSA_PASSWORD}\"\n", source) shouldBe
				"cannot be used, because the value of ocsp at line 2, column 1 is not a block of keys, each " +
				"followed by a colon and a space. $notRepeated"
		}
		profileRefusal("a.json", """{"name": "a", "timestampServer": {"password": hunter2}}""", "files") shouldBe
			"is not valid JSON at line 1, column 47. $jsonAdvice"
		profileRefusal("a.json", """{"name": "a", "ocsp": "${'$'}{OMNISIGN_TSA_PASSWORD}"}""", "files") shouldBe
			"cannot be used, because the value of ocsp at line 1, column 15 is not an object. $notRepeated"
	}
})

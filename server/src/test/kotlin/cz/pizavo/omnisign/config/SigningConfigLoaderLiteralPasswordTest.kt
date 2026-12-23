package cz.pizavo.omnisign.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.domain.model.config.AppConfig
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.slf4j.LoggerFactory
import java.io.File

/**
 * Verifies that [SigningConfigLoader] warns once of each `timestampServer.password` written out in `signing.yml` or in
 * a profile file, in YAML and in JSON, where a `${NAME}` reference belongs: the warning names the file and the profile
 * but not the password, and the policy still loads with it.
 */
class SigningConfigLoaderLiteralPasswordTest : FunSpec({

	val directory = tempdir()
	val reference = "\${OMNISIGN_TSA_PASSWORD}"
	val loader = SigningConfigLoader(env = { if (it == "OMNISIGN_TSA_PASSWORD") "from-environment" else null })

	/** Write [text] into the file [name] of the spec's directory. */
	fun file(name: String, text: String): File =
		directory.resolve(name).apply { parentFile.mkdirs() }.apply { writeText(text) }

	/** The `timestampServer` block of a YAML mapping, with [password] as it is written in the file. */
	fun tsa(password: String): String =
		"timestampServer: { url: \"https://tsa.example\", username: u, password: $password }"

	/** The warning about the password that [source] holds for [holder]. */
	fun warning(source: String, holder: String): String =
		"⚠️  $source holds all or part of timestampServer.password of $holder in clear text, and so does every " +
			"copy and backup of it. Change the password at the timestamp authority, set the new one in an " +
			"environment variable such as OMNISIGN_TSA_PASSWORD, and write password: \"$reference\" instead."

	/** What [block] returns, and the warnings OmniSign's own code logs while it runs. */
	fun <T> withWarnings(block: () -> T): Pair<T, List<String>> {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val omnisignLogger = LoggerFactory.getLogger("cz.pizavo.omnisign") as Logger
		omnisignLogger.addAppender(appender)
		val result = try {
			block()
		} finally {
			omnisignLogger.detachAppender(appender)
		}
		return result to appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}

	/** The policy [file] holds, and the warnings logged while it is loaded. */
	fun load(file: File): Pair<AppConfig, List<String>> = withWarnings { loader.load(file.path) }

	/** The timestamp password of the global default and of each profile of this policy, by the profile's name. */
	fun AppConfig.passwords(): Map<String, String?> =
		mapOf("global" to global.timestampServer?.runtimePassword?.value) +
			profiles.mapValues { (_, profile) -> profile.timestampServer?.runtimePassword?.value }

	test("each password written out is warned of once, naming the file and the profile, and the policy loads") {
		val listed = file("listed/lta.yml", "name: listed\n${tsa("listed-secret")}\n")
		val listedJson = file(
			"listed/lt.json",
			"""{"name":"json","timestampServer":{"url":"https://tsa.example","password":"json-secret"}}""",
		)
		val scanned = file("scanned/inner/b.yaml", "name: scanned\n${tsa("scanned-secret")}\n")
		val policy = file(
			"signing.yml",
			"""
			global:
			  ${tsa("global-secret")}
			profiles:
			  inline:
			    - { name: first, ${tsa("first-secret")} }
			    - { name: second, ${tsa("\"$reference\"")} }
			    - { name: third, ${tsa("third-secret")} }
			  files: [listed/lta.yml, listed/lt.json]
			  directories: [scanned]
			""".trimIndent(),
		)

		val (config, warnings) = load(policy)

		warnings shouldContainExactlyInAnyOrder listOf(
			warning("signingConfigFile '${policy.path}'", "the global default"),
			warning("signingConfigFile '${policy.path}'", "profile 'first'"),
			warning("signingConfigFile '${policy.path}'", "profile 'third'"),
			warning("Profile file '${listed.path}'", "profile 'listed'"),
			warning("Profile file '${listedJson.path}'", "profile 'json'"),
			warning("Profile file '${scanned.canonicalPath}'", "profile 'scanned'"),
		)
		config.passwords() shouldBe mapOf(
			"global" to "global-secret",
			"first" to "first-secret",
			"second" to "from-environment",
			"third" to "third-secret",
			"listed" to "listed-secret",
			"json" to "json-secret",
			"scanned" to "scanned-secret",
		)
	}

	test("a policy in JSON is warned of as well") {
		val policy = file(
			"policy.json",
			"""
			{"global":{"timestampServer":{"url":"https://tsa.example","password":"global-secret"}},
			 "profiles":{"inline":[
			   {"name":"only","timestampServer":{"url":"https://tsa.example","password":"only-secret"}}]}}
			""".trimIndent(),
		)

		val (config, warnings) = load(policy)

		warnings shouldBe listOf(
			warning("signingConfigFile '${policy.path}'", "the global default"),
			warning("signingConfigFile '${policy.path}'", "profile 'only'"),
		)
		config.passwords() shouldBe mapOf("global" to "global-secret", "only" to "only-secret")
	}

	test("a password of which only a part is a reference, or none that is expanded, is warned of") {
		val lowerCase = "\${omnisign_tsa_password}"
		val written = mapOf(
			"\"pre-$reference\"" to "pre-from-environment",
			"\"$reference-post\"" to "from-environment-post",
			"\"$lowerCase\"" to lowerCase,
			"20261223" to "20261223",
		)

		for ((password, used) in written) withClue(password) {
			val policy = file("partly.yml", "global:\n  ${tsa(password)}\n")
			val (config, warnings) = load(policy)

			warnings shouldBe listOf(warning("signingConfigFile '${policy.path}'", "the global default"))
			config.passwords() shouldBe mapOf("global" to used)
		}
	}

	test("a password in a profile without a name, which the policy cannot load, is warned of too") {
		val policy = file("nameless.yml", "profiles:\n  inline:\n    - { ${tsa("nameless-secret")} }\n")

		val (refusal, warnings) = withWarnings { shouldThrow<ConfigLoadException> { loader.load(policy.path) } }

		warnings shouldBe listOf(warning("signingConfigFile '${policy.path}'", "a profile without a name"))
		refusal.message.orEmpty() shouldNotContain "nameless-secret"
	}

	test("a password that only references variables, is blank or is left out is not warned of") {
		val blocks = listOf("\"$reference\"", "\"$reference$reference\"", "\" \"", "~").map(::tsa) +
			"timestampServer: { url: \"https://tsa.example\" }" +
			"defaultHashAlgorithm: SHA256"

		for (block in blocks) withClue(block) {
			load(file("referenced.yml", "global:\n  $block\n")).second.shouldBeEmpty()
		}
	}
})

package cz.pizavo.omnisign.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import cz.pizavo.omnisign.data.secret.EnvironmentSecretReader
import cz.pizavo.omnisign.data.secret.SecretFileFacts
import cz.pizavo.omnisign.data.secret.SecretFileReader
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.slf4j.LoggerFactory
import kotlin.io.path.createTempFile
import kotlin.io.path.fileSize
import kotlin.io.path.writeText

/**
 * Verifies that [ServerConfigLoader] applies value-only environment substitution: `${NAME}`
 * in a YAML value is expanded, while a placeholder in a comment is left untouched (so a
 * commented reference to an unset variable cannot abort startup).
 *
 * `auth.oauthStateSecret` is the one secret with a place in the file, meant for such a placeholder. A key
 * written out there loads as well, and the loader warns of it once, without repeating it.
 */
class ServerConfigLoaderEnvSubstitutionTest : FunSpec({

	val directory = tempdir().toPath()

	/** The warnings OmniSign's own code logs while [block] runs. */
	fun warningsOf(block: () -> Unit): List<String> {
		val appender = ListAppender<ILoggingEvent>().apply { start() }
		val omnisignLogger = LoggerFactory.getLogger("cz.pizavo.omnisign") as Logger
		omnisignLogger.addAppender(appender)
		try {
			block()
		} finally {
			omnisignLogger.detachAppender(appender)
		}
		return appender.list.filter { it.level == Level.WARN }.map { it.formattedMessage }
	}

	test("loadFromString expands an environment variable in a value") {
		val ref = "\${OMNISIGN_TEST_HOST}"
		val loader = ServerConfigLoader(env = { if (it == "OMNISIGN_TEST_HOST") "10.0.0.5" else null })
		val config = loader.loadFromString("""
listen:
  host: "$ref"
""")
		config.listen.host shouldBe "10.0.0.5"
	}

	test("loadFromString does not expand an environment variable in a comment") {
		val ref = "\${OMNISIGN_UNSET}"
		val loader = ServerConfigLoader(env = { null })
		val config = loader.loadFromString("""
# host: "$ref"
development: false
""")
		config.development shouldBe false
	}

	test("loadFromString fails fast when a value references an unset variable") {
		val ref = "\${OMNISIGN_UNSET}"
		val loader = ServerConfigLoader(env = { null })
		val ex = shouldThrow<IllegalStateException> {
			loader.loadFromString("""
listen:
  host: "$ref"
""")
		}
		ex.message.shouldNotBeNull()
		ex.message!! shouldContain "OMNISIGN_UNSET"
	}

	test("loadFromString expands an OMNISIGN_ placeholder from the file its variable with _FILE names") {
		val ref = "\${OMNISIGN_OAUTH_NONCE_SECRET}"
		val nonceFile = createTempFile(directory, "nonce").also { it.writeText("nonce-secret\n") }
		val acceptingReader = EnvironmentSecretReader(
			SecretFileReader(
				probe = { SecretFileFacts(isRegularFile = true, size = it.fileSize(), ownerUid = 1000, mode = 0b110_000_000, fileSystemType = "tmpfs") },
				effectiveUid = { 1000 },
			),
			osName = "Linux",
		)
		val environment = mapOf("OMNISIGN_OAUTH_NONCE_SECRET_FILE" to nonceFile.toString())
		val loader = ServerConfigLoader(placeholderResolver(acceptingReader, environment::get))
		val config = loader.loadFromString("""
auth:
  oauthStateSecret: "$ref"
""")
		config.auth?.oauthStateSecret?.value shouldBe "nonce-secret"
	}

	test("load warns once of an oauthStateSecret written out in the file, naming the file but not the key") {
		val file = createTempFile(directory, "server", ".yml")
		file.writeText("auth:\n  enabled: true\n  oauthStateSecret: written-out-key\n")
		val ref = "\${OMNISIGN_OAUTH_NONCE_SECRET}"

		val warnings = warningsOf {
			ServerConfigLoader(env = { null }).load(file.toString()).auth?.oauthStateSecret?.value shouldBe "written-out-key"
		}

		warnings shouldBe listOf(
			"⚠️  The server configuration file ${file.toFile().absolutePath} holds all or part of the key of " +
				"auth.oauthStateSecret in clear text, and so does every copy and backup of it. Generate a new key, set it in the " +
				"OMNISIGN_OAUTH_NONCE_SECRET environment variable, and write oauthStateSecret: \"$ref\" instead.",
		)
	}

	test("load warns of a placeholder it does not expand, whose text is then the key itself") {
		val lowerCase = "\${omnisign_oauth_nonce_secret}"
		val loader = ServerConfigLoader(env = { "expanded" })

		warningsOf {
			val config = loader.loadFromString("auth:\n  oauthStateSecret: \"$lowerCase\"")
			config.auth?.oauthStateSecret?.value shouldBe lowerCase
		} shouldHaveSize 1
	}

	test("load warns of an oauthStateSecret of which only a part references a variable") {
		val ref = "\${OMNISIGN_OAUTH_NONCE_SECRET}"
		val loader = ServerConfigLoader(env = { "nonce-secret" })

		warningsOf {
			val config = loader.loadFromString("auth:\n  oauthStateSecret: \"written-out-$ref\"")
			config.auth?.oauthStateSecret?.value shouldBe "written-out-nonce-secret"
		} shouldHaveSize 1
	}

	test("load does not warn of an oauthStateSecret that references a variable, is blank or is left out") {
		val ref = "\${OMNISIGN_OAUTH_NONCE_SECRET}"
		val loader = ServerConfigLoader(env = { "nonce-secret" })
		val documents = listOf(
			"auth:\n  oauthStateSecret: \"$ref\"",
			"auth:\n  oauthStateSecret: \" \"",
			"auth:\n  oauthStateSecret: ~",
			"auth:\n  enabled: false",
			"development: false",
		)

		warningsOf { documents.forEach(loader::loadFromString) }.shouldBeEmpty()
	}
})

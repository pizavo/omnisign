package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.data.serializer.SensitiveJacksonSerializer
import cz.pizavo.omnisign.data.serializer.configYamlMapperBuilder
import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.github.oshai.kotlinlogging.KotlinLogging
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.module.SimpleModule
import tools.jackson.module.kotlin.KotlinModule
import java.io.File

private val logger = KotlinLogging.logger {}

/**
 * Loads [ServerConfig] from a YAML file.
 *
 * Resolution order:
 * 1. Explicit `path` argument to [load] (e.g. from a CLI flag).
 * 2. `OMNISIGN_SERVER_CONFIG` environment variable.
 * 3. `server.yml` in the current working directory.
 * 4. Built-in defaults ([ServerConfig] no-arg constructor) — with a WARN telling the
 *    operator how to find the bundled `server.example.yml` template.
 *
 * **No classpath fallback.** Earlier revisions silently loaded a bundled `/server.yml`
 * resource from the JAR when none of the file paths matched. That collapsed three
 * distinct operator intents — "I want defaults", "I want the shipped example", "I
 * forgot to create my config" — into the same fail-open runtime, and the example
 * happened to ship with `development: true` plus other dev-friendly values. The
 * resource is now named `server.example.yml`, lives in the JAR purely as
 * documentation (`jar xf <jar> server.example.yml` extracts it), and the loader does
 * not consult it. Operators who run the JAR without any of paths (1)–(3) get Kotlin
 * defaults and the validators in `moduleWith` decide whether to start.
 *
 * **Environment variable substitution.** The YAML is parsed to a tree, then any `${NAME}`
 * placeholder in a string value is replaced (keys and comments are never substituted). The
 * variable name must match `[A-Z_][A-Z0-9_]*` (uppercase, digits, underscores). This is
 * how a small number of config values (e.g. an external base URL, or `auth.oauthStateSecret`)
 * can come from the environment; the dedicated operator secrets are read by [ServerSecrets]
 * instead. An `OMNISIGN_` name may also come from a file or a systemd credential, see
 * [placeholderResolver]. Missing referenced env vars cause load to fail with a clear error.
 * An `auth.oauthStateSecret` written out in the file loads as well, with a warning, see
 * [warnOfLiteralStateSecret].
 *
 * **Strict unknown-key parsing.** Jackson is configured with
 * [DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES] enabled so any YAML key that does
 * not map to a property on the corresponding model class causes startup to fail with an
 * error saying where the key stands and which ones its block accepts. The motivation is purely
 * security: a silent ignore turns typos in security-critical keys into invisibly
 * disabled defenses — `auth: { enable: true }` (missing the trailing `d`) would parse
 * as "auth block present but `enabled` defaults to false" and leave every route open;
 * `tls: { keystorePat: "..." }` would skip TLS entirely; etc. Failing loudly forces
 * every misconfiguration through an explicit fix instead of through unnoticed
 * fail-open behavior.
 *
 * **No repeated keys.** [DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY] is enabled as well,
 * so a key given twice in one mapping fails the load, naming both places, where Jackson would
 * otherwise keep the later value. YAML 1.2 forbids such a key, and keeping the later value is
 * fail-open in the same way as a typo: a second `auth:` block further down, meant to add
 * `allowedRedirectUris`, would replace the first block whole, and with it `enabled: true`. Every
 * load reads the document into a tree first, which is where the feature applies.
 *
 * **No value in an error.** A load that fails throws out of `main` into the server's log, so its
 * message names the file and the place, and never a value, which may be a secret or have been read from
 * one through a placeholder, nor an unknown key, which may be a part of one. [ConfigDocument] words it.
 *
 * @param env Returns the value a `${NAME}` placeholder stands for, or `null` when it is set nowhere.
 * @param processEnvironment Returns the value of a variable, from which `OMNISIGN_SERVER_CONFIG` is
 *   read; the process environment by default.
 * @param workingDirectory The directory `server.yml` is looked for in; by default the empty path,
 *   which stands for the working directory of the process.
 */
class ServerConfigLoader(
	private val env: (String) -> String? = placeholderResolver(),
	private val processEnvironment: (String) -> String? = System::getenv,
	private val workingDirectory: File = File(""),
) {

	/**
	 * The strict mapper behind [load] and [loadFromString]. It refuses to write a [Sensitive], so the
	 * secrets in a loaded [ServerConfig] cannot be written back out through it. Internal so the specs
	 * can check that.
	 */
	internal val mapper: ObjectMapper = configYamlMapperBuilder()
		.addModule(KotlinModule.Builder().build())
		.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
		.enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
		.addModule(
			SimpleModule()
				.addDeserializer(SsoProviderConfig::class.java, SsoProviderConfigDeserializer())
				.addDeserializer(
					Sensitive::class.java,
					@Suppress("UNCHECKED_CAST")
					(SensitiveStringJacksonDeserializer() as ValueDeserializer<Sensitive<*>>),
				)
				.addSerializer(Sensitive::class.java, SensitiveJacksonSerializer()),
		)
		.addHandler(RemovedSecretFieldHandler())
		.build()

	/**
	 * Load the server configuration from the first available source.
	 *
	 * @param path Optional explicit path to the YAML file.
	 * @return Parsed [ServerConfig], or a default instance when no config file is found.
	 * @throws IllegalArgumentException when the file found cannot be used, as [bind] tells.
	 */
	fun load(path: String? = null): ServerConfig {
		val file = resolveFile(path)
		if (file == null) {
			logger.warn {
				"No server.yml found — using built-in Kotlin defaults, which require an " +
					"explicit cors: block AND either host: 127.0.0.1 (loopback) or a " +
					"tls:/proxy: block before the server will start. Copy server.example.yml " +
					"(bundled in this JAR; extract with `jar xf <jar> server.example.yml`) " +
					"to server.yml in the working directory, set $ENV_VAR to its path, or " +
					"pass --config <path>."
			}
			return ServerConfig()
		}
		logger.info { "Loading server configuration from ${file.absolutePath}" }
		return bind(file.readText(Charsets.UTF_8), "The server configuration file ${file.absolutePath}")
	}

	/**
	 * Resolve a filesystem config file from the explicit path, environment variable, or CWD,
	 * returning `null` when none is found so [load] can fall back to Kotlin defaults.
	 *
	 * Intentionally does NOT consult the JAR's bundled `/server.example.yml` resource —
	 * the bundled file is documentation, never auto-loaded. See the class-level KDoc.
	 */
	private fun resolveFile(explicitPath: String?): File? {
		if (explicitPath != null) {
			val f = File(explicitPath)
			if (f.isFile) return f
			logger.warn { "Explicit config path $explicitPath does not exist — falling back" }
		}

		val envPath = processEnvironment(ENV_VAR)
		if (!envPath.isNullOrBlank()) {
			val f = File(envPath)
			if (f.isFile) return f
			logger.warn { "$ENV_VAR=$envPath does not exist — falling back" }
		}

		val cwd = workingDirectory.resolve(DEFAULT_FILE_NAME)
		if (cwd.isFile) return cwd

		return null
	}

	/**
	 * Load the server configuration from a raw YAML string.
	 *
	 * Primarily intended for testing so that a config can be provided inline without a file.
	 * Env var substitution is applied here too, matching production behavior.
	 *
	 * @param yaml YAML content to parse.
	 * @return Parsed [ServerConfig].
	 * @throws IllegalArgumentException when [yaml] cannot be used, as [bind] tells.
	 */
	fun loadFromString(yaml: String): ServerConfig = bind(yaml, "The YAML document")

	/**
	 * Bind the YAML document [yaml] to a [ServerConfig], expanding `${NAME}` placeholders in its
	 * values first.
	 *
	 * @param source What [yaml] was read from, named at the start of the message that refuses it.
	 * @throws IllegalArgumentException when the document holds no configuration: it is empty, or
	 *   holds only comments, a `---` marker, `~` or `null`, which Jackson binds to no object at all;
	 *   and when [ConfigDocument] cannot parse or bind it.
	 */
	private fun bind(yaml: String, source: String): ServerConfig {
		val document = ConfigDocument(mapper, yaml, source)
		val tree = document.readTree()
		require(tree != null && !tree.isNull && !tree.isMissingNode) {
			"$source holds no configuration: it is empty, or holds only comments, `---`, `~` or " +
				"`null`. Write the server's configuration in it; server.example.yml shows one."
		}
		warnOfLiteralStateSecret(tree, source)
		substituteTreeValues(tree, env)
		return document.bind(tree, ServerConfig::class.java)
	}

	/**
	 * Warn when `auth.oauthStateSecret` in [tree], whose placeholders are not expanded yet, is the
	 * key itself, or a part of it, rather than a `${NAME}` reference to it. The key signs the OAuth2 `state` parameter,
	 * and in the file it travels with every copy and backup. Such a file still loads, so that a
	 * server that has run with one goes on running. The warning is one line, without the key.
	 *
	 * @param source What [tree] was read from, named at the start of the warning.
	 */
	private fun warnOfLiteralStateSecret(tree: JsonNode, source: String) {
		val key = tree.path("auth").path("oauthStateSecret").asString("")
		if (!holdsLiteralText(key)) return
		logger.warn {
			"⚠️  $source holds all or part of the key of auth.oauthStateSecret in clear text, and so does every " +
				"copy and backup of it. Generate a new key, set it in the OMNISIGN_OAUTH_NONCE_SECRET environment variable, and " +
				"write oauthStateSecret: \"\${OMNISIGN_OAUTH_NONCE_SECRET}\" instead."
		}
	}

	companion object {
		private const val ENV_VAR = "OMNISIGN_SERVER_CONFIG"
		private const val DEFAULT_FILE_NAME = "server.yml"
	}
}


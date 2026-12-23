package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.data.repository.readConfigText
import cz.pizavo.omnisign.data.serializer.SensitiveJacksonSerializer
import cz.pizavo.omnisign.data.serializer.configYamlMapperBuilder
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ProfileConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.invalidAlgorithmDateError
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import io.github.oshai.kotlinlogging.KotlinLogging
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.ValueDeserializer
import tools.jackson.databind.cfg.MapperBuilder
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import tools.jackson.module.kotlin.KotlinModule
import java.io.File

private val logger = KotlinLogging.logger {}

/**
 * Loads the provider's [SigningConfig] from `signing.yml` (or a `.json` equivalent) and folds
 * it into an [AppConfig] for the read-only server.
 *
 * **Format.** YAML is primary; a file whose name ends in `.json` is parsed as JSON. Both
 * share the same strict mapper, so a provider can build its own abstraction around the JSON
 * representation. A byte order mark at the start of a file is dropped, as the JSON parser refuses
 * one.
 *
 * **Environment substitution.** The document is parsed to a tree first, then every `${NAME}`
 * placeholder inside a string *value* is expanded from the environment via [substituteTreeValues]
 * (keys and comments are never touched, because comments are already gone after parsing); an
 * unset variable referenced by a value fails fast. Any value can therefore come from the
 * environment, including the TSA password (`password: "${OMNISIGN_TSA_PASSWORD}"`, see
 * [TimestampServerConfigMixin]) — so a secret is referenced by the file but never stored in it.
 * An `OMNISIGN_` name may also come from a file or a systemd credential, see [placeholderResolver].
 *
 * **Strict parsing.** [DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES] is enabled, so any
 * key that does not map to a property — including the `AppConfig` fields excluded from the
 * provider schema (`activeProfile`, `tlDrafts`, `renewalJobs`, `schedulerConfig`) — fails
 * startup rather than being silently ignored. [DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY]
 * is enabled too, so a key given twice in one mapping of any file the policy reads fails startup
 * rather than the later value replacing the earlier one: a second `validation:` under `global:`
 * would otherwise drop the first one's `trustedCertificates`, which [TrustReconciler] would then
 * remove from the trust store.
 *
 * **TSA credentials.** The OS-keyring `credentialKey` is rejected: a headless server has no
 * keyring, so the password is supplied from the environment via `password` instead. A password written
 * out there works too, and the loader logs a warning for each one, naming the file and the profile but
 * not the password.
 *
 * **Proxy.** A `proxy` under `global` is rejected: the proxy of the server's online requests is
 * set in `server.yml` ([ServerConfig.outboundProxy]).
 *
 * **Algorithm dates.** A `policyUpdateDate` or an `expirationDateOverrides` date that is not in
 * the form `YYYY-MM-DD`, in the global validation settings or a profile's, is rejected: the
 * validation policy would pass over it and keep the date it holds, so an override meant to retire
 * an algorithm sooner would do nothing.
 *
 * **Profile assembly.** [ProfileSources.inline], every file in [ProfileSources.files], and
 * every `*.yml` / `*.yaml` file found by recursively scanning each [ProfileSources.directories]
 * entry (hidden entries skipped) are combined into a single map keyed by [ProfileConfig.name].
 * A name appearing twice from any source is a hard error. Relative `files` / `directories`
 * paths resolve against the directory containing the signing.yml file.
 *
 * **Fail-fast.** A configured-but-missing file, a malformed/unknown-key document, a key given
 * twice in one mapping of it or of a profile file, a missing referenced profile file or
 * directory, a duplicate profile name, an unset environment variable referenced by a value, a
 * `credentialKey`, an explicitly-configured `PADES_BASELINE_T` signature level, or an algorithm
 * date that is not in the form `YYYY-MM-DD` all throw, so a misconfiguration stops the server at
 * startup instead of surfacing on the first request. The error lands in the server's log, so one
 * about a document that cannot be parsed or bound names the file and the place, and never a value or an
 * unknown key ([ConfigDocument]).
 *
 * @param env Environment-variable resolver, injectable for testing. Defaults to
 *   [placeholderResolver] over the process environment.
 */
class SigningConfigLoader(private val env: (String) -> String? = placeholderResolver()) {

	/**
	 * Load and resolve the signing configuration referenced by [path].
	 *
	 * @param path Filesystem path from `server.yml`'s `signingConfigFile`, or `null` when the
	 *   operator configured none.
	 * @return The resolved [AppConfig]. When [path] is `null`, built-in defaults with no
	 *   profiles are returned (with a WARN); the home-directory config file is never read.
	 * @throws IllegalArgumentException if [path] is set but missing/invalid, a referenced
	 *   profile file or directory is missing, two profiles share a name, a `credentialKey`
	 *   or a global `proxy` is present, or an algorithm date is not in the form `YYYY-MM-DD`. [IllegalStateException]
	 *   if a value references an unset environment variable. [IllegalArgumentException] too if the
	 *   file, or a profile file it names, holds no configuration: it is empty, or holds only
	 *   comments, a `---` marker, `~` or `null`, or when [ConfigDocument] cannot parse or bind either,
	 *   as with a YAML alias, an unknown key, or a key given twice in one mapping.
	 */
	fun load(path: String?): AppConfig {
		if (path == null) {
			logger.warn {
				"No signingConfigFile configured — using built-in signing defaults with no " +
					"profiles. Set signingConfigFile in server.yml to provide a signing/validation policy."
			}
			return AppConfig(global = GlobalConfig())
		}
		val file = File(path)
		require(file.isFile) {
			"signingConfigFile '$path' does not exist or is not a file. Provide a valid " +
				"signing.yml path or remove signingConfigFile from server.yml."
		}
		logger.info { "Loading signing configuration from ${file.absolutePath}" }
		val signingConfig = parse(file, SigningConfig::class.java, "signingConfigFile '$path'") {
			"signingConfigFile '$path' holds no configuration: it is empty, or holds only comments, " +
				"`---`, `~` or `null`. Write the signing policy in it, or remove signingConfigFile from server.yml."
		}
		return assemble(signingConfig, file.parentFile ?: File("."))
	}

	/**
	 * Parse [file] (by extension) into [type], expanding `${NAME}` environment placeholders in
	 * string values only.
	 *
	 * The document is read into a JSON tree first; expansion runs over the tree's string
	 * values (so YAML comments, already discarded by the parser, are never substituted); the
	 * tree is then bound to [type] under the strict mapper.
	 *
	 * @param source How the messages about [file] name it.
	 * @param emptyMessage The message that refuses a document holding no configuration.
	 * @throws IllegalArgumentException with [emptyMessage] when the document holds no configuration:
	 *   it is empty, or holds only comments, a `---` marker, `~` or `null`, which Jackson binds to no
	 *   object at all; and when [ConfigDocument] cannot parse or bind it.
	 */
	private fun <T> parse(file: File, type: Class<T>, source: String, emptyMessage: () -> String): T {
		val document = ConfigDocument(mapperFor(file), file.toPath().readConfigText(), source)
		val tree = document.readTree()
		require(tree != null && !tree.isNull && !tree.isMissingNode, emptyMessage)
		warnOfLiteralTsaPasswords(tree, type, source)
		substituteTreeValues(tree, env)
		return document.bind(tree, type)
	}

	/**
	 * Warn of each `timestampServer.password` in [tree], whose placeholders are not expanded yet, that is
	 * the password itself, or a part of it, rather than a `${NAME}` reference to it. In the file it travels
	 * with every copy and backup. Such a file still loads, so that a server that has run with one goes on
	 * running. Each warning is one line, without the password.
	 *
	 * @param type What [tree] is bound to: a whole [SigningConfig], with a timestamp server under
	 *   `global` and in each inline profile, or the one profile of a profile file.
	 * @param source How the warnings name the file.
	 */
	private fun warnOfLiteralTsaPasswords(tree: JsonNode, type: Class<*>, source: String) {
		val holders = if (type == SigningConfig::class.java) {
			listOf("the global default" to tree.path("global")) +
				tree.path("profiles").path("inline").values().map { profileLabel(it) to it }
		} else {
			listOf(profileLabel(tree) to tree)
		}
		for ((holder, settings) in holders) {
			if (!holdsLiteralText(settings.path("timestampServer").path("password").asString(""))) continue
			logger.warn {
				"⚠️  $source holds all or part of timestampServer.password of $holder in clear text, and so does " +
					"every copy and backup of it. Change the password at the timestamp authority, set the new one in " +
					"an environment variable such as OMNISIGN_TSA_PASSWORD, and write " +
					"password: \"\${OMNISIGN_TSA_PASSWORD}\" instead."
			}
		}
	}

	/** How a warning names the profile [settings] declares, whose name startup has not checked yet. */
	private fun profileLabel(settings: JsonNode): String =
		settings.path("name").asString("").ifBlank { null }?.let { "profile '$it'" } ?: "a profile without a name"

	/**
	 * Fold [signingConfig] into an [AppConfig], resolving and merging every profile source
	 * relative to [baseDir], then reject any unsupported keyring credential or explicitly-configured
	 * B-T signature level.
	 *
	 * @param signingConfig Parsed provider schema.
	 * @param baseDir Directory the relative `files` / `directories` paths resolve against.
	 * @return The assembled [AppConfig] with profiles keyed by [ProfileConfig.name].
	 */
	private fun assemble(signingConfig: SigningConfig, baseDir: File): AppConfig {
		val profiles = LinkedHashMap<String, ProfileConfig>()

		fun register(profile: ProfileConfig, source: String) {
			val previous = profiles.put(profile.name, profile)
			require(previous == null) {
				"Duplicate profile name '${profile.name}' (from $source). Profile names must be " +
					"unique across inline, files, and directories."
			}
		}

		signingConfig.profiles.inline.forEach { register(it, "inline") }

		signingConfig.profiles.files.forEach { entry ->
			val file = resolve(baseDir, entry)
			require(file.isFile) {
				"Profile file '$entry' (resolved to ${file.path}) does not exist or is not a file."
			}
			register(parseProfile(file), "file ${file.path}")
		}

		signingConfig.profiles.directories
			.map { resolve(baseDir, it).canonicalFile }
			.distinct()
			.forEach { dir ->
				require(dir.isDirectory) {
					"Profile directory '${dir.path}' does not exist or is not a directory."
				}
				dir.walkTopDown()
					.onEnter { it == dir || !it.name.startsWith(".") }
					.filter { it.isFile && !it.name.startsWith(".") && it.extension.lowercase() in PROFILE_EXTENSIONS }
					.forEach { register(parseProfile(it), "directory ${dir.path}") }
			}

		val appConfig = AppConfig(global = signingConfig.global, profiles = profiles)
		rejectProxy(appConfig)
		rejectKeyringCredentials(appConfig)
		rejectExplicitBaselineT(appConfig)
		rejectInvalidAlgorithmDates(appConfig)
		return appConfig
	}

	/**
	 * Reject a `proxy` under `global`: the proxy of the server's online requests belongs to the
	 * server's host, so `server.yml` sets it in its `outboundProxy` block, and its password comes
	 * from the environment, never from a file.
	 *
	 * @param config The assembled configuration to check.
	 */
	private fun rejectProxy(config: AppConfig) {
		require(config.global.proxy == null) {
			"global.proxy cannot be set in signing.yml. Set the proxy of the server's online requests in " +
				"the outboundProxy block of server.yml, and its password in ${ServerSecrets.PROXY_PASSWORD_ENV}."
		}
	}

	/**
	 * Reject the OS-keyring `credentialKey` on any timestamp-server config: a headless server
	 * has no keyring, so the TSA password must come from the environment via `password`.
	 *
	 * @param config The assembled configuration to check.
	 */
	private fun rejectKeyringCredentials(config: AppConfig) {
		requireNoCredentialKey(config.global.timestampServer, "global")
		config.profiles.values.forEach { requireNoCredentialKey(it.timestampServer, "profile '${it.name}'") }
	}

	/**
	 * Throw when [timestampServer] carries a [TimestampServerConfig.credentialKey].
	 *
	 * @param timestampServer The TSA config to check, or `null`.
	 * @param source Human-readable origin used in the error message.
	 */
	private fun requireNoCredentialKey(timestampServer: TimestampServerConfig?, source: String) {
		require(timestampServer?.credentialKey == null) {
			"timestampServer.credentialKey (OS keyring lookup) is not supported on the server " +
				"($source). Supply the TSA password from the environment via " +
				"password: \"\${ENV_VAR}\" instead."
		}
	}

	/**
	 * Reject an explicitly-configured [SignatureLevel.PADES_BASELINE_T] on the global default or any
	 * profile. B-T is never a configuration target — it is only reached at runtime as a degradation,
	 * applied automatically when a B-LT signature cannot obtain revocation data. A provider that wants
	 * a timestamp configures [SignatureLevel.PADES_BASELINE_LT]; if revocation is unavailable the
	 * signature degrades to B-T on its own (surfaced via the signing result's revocation warning).
	 * This also keeps the server consistent with the desktop UI, whose timestamp toggles can only ever
	 * produce B, B-LT, or B-LTA.
	 *
	 * @param config The assembled configuration to check.
	 */
	private fun rejectExplicitBaselineT(config: AppConfig) {
		requireNotBaselineT(config.global.defaultSignatureLevel, "global defaultSignatureLevel")
		config.profiles.values.forEach { requireNotBaselineT(it.signatureLevel, "profile '${it.name}'") }
	}

	/**
	 * Throw when [level] is [SignatureLevel.PADES_BASELINE_T].
	 *
	 * @param level The configured signature level to check, or `null` (a profile inheriting the global).
	 * @param source Human-readable origin used in the error message.
	 */
	private fun requireNotBaselineT(level: SignatureLevel?, source: String) {
		require(level != SignatureLevel.PADES_BASELINE_T) {
			"signatureLevel PADES_BASELINE_T cannot be configured ($source). Use PADES_BASELINE_LT — " +
				"B-T is only a runtime fallback, applied automatically when revocation data cannot be obtained."
		}
	}

	/**
	 * Reject an algorithm constraint date that is not in the form `YYYY-MM-DD`, in the global
	 * validation settings or any profile's, as [invalidAlgorithmDateError] finds it. The message
	 * names the field, the text it holds and, for a profile, the profile.
	 *
	 * @param config The assembled configuration to check.
	 */
	private fun rejectInvalidAlgorithmDates(config: AppConfig) {
		val error = config.global.invalidAlgorithmDateError()
			?: config.profiles.values.firstNotNullOfOrNull { it.invalidAlgorithmDateError() }
			?: return
		throw IllegalArgumentException(error.message)
	}

	/**
	 * Parse a single bare [ProfileConfig] from [file], choosing the mapper by extension and
	 * expanding environment placeholders in its values.
	 */
	private fun parseProfile(file: File): ProfileConfig =
		parse(file, ProfileConfig::class.java, "Profile file '${file.path}'") {
		"Profile file '${file.path}' holds no profile: it is empty, or holds only comments, `---`, " +
			"`~` or `null`. Write a profile in it, or remove it."
	}

	/**
	 * Select the JSON mapper for a `.json` file and the YAML mapper otherwise.
	 */
	private fun mapperFor(file: File): ObjectMapper =
		if (file.extension.equals("json", ignoreCase = true)) jsonMapper else yamlMapper

	/**
	 * Resolve [path] against [baseDir] when relative, or return it unchanged when absolute.
	 */
	private fun resolve(baseDir: File, path: String): File {
		val file = File(path)
		return if (file.isAbsolute) file else File(baseDir, path)
	}

	companion object {
		/**
		 * File extensions scanned inside a [ProfileSources.directories] entry.
		 */
		private val PROFILE_EXTENSIONS = setOf("yml", "yaml")

		/**
		 * Shared strict YAML mapper. Jackson `ObjectMapper`s are thread-safe once configured, so a
		 * single instance is reused across every [SigningConfigLoader] (one is built per app boot)
		 * rather than rebuilding the module stack each time. Internal so the specs can check that it
		 * refuses to write the TSA password back out.
		 */
		internal val yamlMapper: ObjectMapper = strictMapper(configYamlMapperBuilder())

		/**
		 * Shared strict JSON mapper, used for `.json` profile/policy files. See [yamlMapper].
		 */
		internal val jsonMapper: ObjectMapper = strictMapper(JsonMapper.builder())

		/**
		 * Build a mapper from [builder] with the shared strict configuration: the Kotlin module,
		 * fail-on-unknown and fail-on-repeated keys, the [TimestampServerConfigMixin], the [Sensitive] string
		 * deserializer, and [SensitiveJacksonSerializer], which refuses to write one back out. The
		 * mixin exposes the TSA password as `password` for reading, so without that serializer a
		 * write through either mapper would carry it.
		 */
		private fun strictMapper(builder: MapperBuilder<*, *>): ObjectMapper =
			builder
				.addModule(KotlinModule.Builder().build())
				.enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
				.enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
				.addMixIn(TimestampServerConfig::class.java, TimestampServerConfigMixin::class.java)
				.addModule(
					SimpleModule()
						.addDeserializer(
							Sensitive::class.java,
							@Suppress("UNCHECKED_CAST")
							(SensitiveStringJacksonDeserializer() as ValueDeserializer<Sensitive<*>>),
						)
						.addSerializer(Sensitive::class.java, SensitiveJacksonSerializer()),
				)
				.build()
	}
}

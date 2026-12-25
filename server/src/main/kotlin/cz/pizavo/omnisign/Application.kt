package cz.pizavo.omnisign

import cz.pizavo.omnisign.api.requestBodyLimit
import cz.pizavo.omnisign.api.routes.HEALTH_PATH
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerConfigLoader
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.config.SigningConfigLoader
import cz.pizavo.omnisign.config.TlsConfig
import cz.pizavo.omnisign.config.TrustReconciler
import cz.pizavo.omnisign.config.isLoopbackHost
import cz.pizavo.omnisign.config.shortenedAccessTokenWarning
import cz.pizavo.omnisign.config.timestampPasswordInClearWarnings
import cz.pizavo.omnisign.config.unsatisfiableSigningTargets
import cz.pizavo.omnisign.config.unusedTlsBlockNotice
import cz.pizavo.omnisign.config.validateAuthConfig
import cz.pizavo.omnisign.config.validateCorsConfig
import cz.pizavo.omnisign.config.validateDocumentRequestsConfig
import cz.pizavo.omnisign.config.validateOperationsConfig
import cz.pizavo.omnisign.config.validateOutboundProxyConfig
import cz.pizavo.omnisign.config.validateProxyConfig
import cz.pizavo.omnisign.config.validateRateLimitConfig
import cz.pizavo.omnisign.config.validateTlsConfig
import cz.pizavo.omnisign.config.validateTransportSecurity
import cz.pizavo.omnisign.data.service.PcscMonitorService
import cz.pizavo.omnisign.data.service.Pkcs11CacheInvalidator
import cz.pizavo.omnisign.data.service.Pkcs11WarmupService
import cz.pizavo.omnisign.auth.HandoffCodeStore
import cz.pizavo.omnisign.auth.LoginRequestStore
import cz.pizavo.omnisign.auth.PkceVerifierStore
import cz.pizavo.omnisign.auth.RefreshTokenStore
import cz.pizavo.omnisign.data.service.TrustedListRefreshScheduler
import cz.pizavo.omnisign.di.appModule
import cz.pizavo.omnisign.di.jvmRepositoryModule
import cz.pizavo.omnisign.di.serverModule
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.plugins.*
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.oshai.kotlinlogging.KotlinLoggingConfiguration
import io.ktor.client.engine.HttpClientEngine
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.hours
import org.koin.ktor.ext.get
import org.koin.ktor.plugin.Koin
import java.io.File
import java.nio.file.Path
import java.security.KeyStore
import java.security.PrivateKey
import java.security.UnrecoverableKeyException
import kotlin.system.exitProcess

/**
 * Logger of the server entry point.
 *
 * Creating it is the process's first use of [KotlinLogging], so the library's
 * "kotlin-logging: initializing..." banner is switched off just before: the banner goes to
 * standard output, the server's log stream, ahead of the first formatted log line.
 */
private val logger = run {
	KotlinLoggingConfiguration.logStartupMessage = false
	KotlinLogging.logger {}
}

/**
 * Server entry point.
 *
 * Loads [ServerConfig] from `server.yml` and starts a Netty embedded server.
 *
 * When TLS is configured and reverse-proxy mode is inactive (`proxy` absent or
 * `proxy.enabled: false`), [directTlsConnectors] adds a TLS connector that offers the protocol
 * versions `tls.enabledProtocols` lists, TLS 1.3 and TLS 1.2 unless it says otherwise, with HTTP/2
 * ALPN negotiation, and a plain HTTP connector on `listen.port`, where [configureHttpsRedirect]
 * answers only the health check. Otherwise, a plain HTTP connector alone is used (suitable for
 * deployment behind a TLS-terminating reverse proxy).
 *
 * The server first checks that it can open these ports ([unavailablePort]). When it cannot, it logs why in
 * one line and exits with status 1, before the application module changes anything that a server which
 * already runs on them uses.
 *
 * The `--config <path>` argument can be passed on the command line to point to a non-default
 * YAML config file location.
 */
fun main(args: Array<String>) {
	cz.pizavo.omnisign.data.repository.DssServiceFactory.enableAiaCaIssuerFetching()
	cz.pizavo.omnisign.data.repository.LimitedKeyConverter.installAtStart()
	cz.pizavo.omnisign.data.util.routeJavaUtilLoggingToSlf4j()
	cz.pizavo.omnisign.data.util.allowSystemKerberosLogin()

	val configPath = args.indexOf("--config").takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
	val serverConfig = ServerConfigLoader().load(configPath)
	val secrets = ServerSecrets.resolveFromEnv(serverConfig)

	if (serverConfig.development && !isLoopbackHost(serverConfig.listen.host)) {
		error(
			"Refusing to start: development mode (development: true) is incompatible with a " +
					"non-loopback host '${serverConfig.listen.host}'. Development mode enables verbose " +
					"error pages and other behaviour that exposes internal details to anyone who " +
					"can reach the port. Either bind to a loopback address (127.0.0.1 or ::1) or " +
					"set development: false in server.yml.",
		)
	}

	System.setProperty("io.ktor.development", serverConfig.development.toString())
	if (serverConfig.development) {
		logger.info { "Development mode is ENABLED" }
	}

	val tlsCfg = serverConfig.tls?.takeUnless { serverConfig.proxy?.enabled == true }

	unavailablePort(serverConfig.listen, tlsCfg, ::openAndClose)?.let { reason ->
		logger.error { "Refusing to start: $reason" }
		exitProcess(1)
	}

	if (tlsCfg != null) {
		val keystorePassword = checkNotNull(secrets.tlsKeystorePassword) {
			"TLS is configured but tlsKeystorePassword was not resolved — this is a programming " +
					"error in ServerSecrets.resolveFromEnv (env var should already be required)."
		}
		val privateKeyPassword = secrets.tlsPrivateKeyPassword ?: keystorePassword
		val keyStore = loadKeyStore(tlsCfg.keystorePath, keystorePassword)

		logger.info {
			"TLS on ${serverConfig.listen.host}:${tlsCfg.port} (${tlsCfg.enabledProtocols.joinToString("/")}, " +
				"HTTP/2 ALPN); plain HTTP on port ${serverConfig.listen.port} redirects there, except $HEALTH_PATH"
		}
		embeddedServer(
			Netty,
			environment = applicationEnvironment { },
			configure = {
				directTlsConnectors(serverConfig.listen, tlsCfg, keyStore, keystorePassword, privateKeyPassword)
			},
		) {
			moduleWith(serverConfig, secrets)
		}.start(wait = true)
	} else {
		if (serverConfig.proxy?.enabled == true) {
			logger.info { "Proxy mode enabled — plain HTTP on ${serverConfig.listen.host}:${serverConfig.listen.port}" }
		} else {
			logger.info { "No TLS configured — plain HTTP on ${serverConfig.listen.host}:${serverConfig.listen.port}" }
		}

		embeddedServer(
			Netty,
			port = serverConfig.listen.port,
			host = serverConfig.listen.host,
		) {
			moduleWith(serverConfig, secrets)
		}.start(wait = true)
	}
}

/**
 * Add the TLS connector [tls] describes to this engine configuration, bound to [host]. It serves the
 * key and certificate chain stored under [TlsConfig.keyAlias] in [keyStore], and offers only the
 * protocol versions in [TlsConfig.enabledProtocols], which Ktor's Netty engine sets on the SSL engine
 * of every connection it accepts.
 *
 * @param tls The `tls` block of `server.yml`.
 * @param host The address the connector binds.
 * @param keyStore The keystore that holds the server's key.
 * @param keystorePassword The password of [keyStore].
 * @param privateKeyPassword The password of the key.
 */
internal fun ApplicationEngine.Configuration.tlsConnector(
	tls: TlsConfig,
	host: String,
	keyStore: KeyStore,
	keystorePassword: Sensitive<String>,
	privateKeyPassword: Sensitive<String>,
) {
	sslConnector(
		keyStore = keyStore,
		keyAlias = tls.keyAlias,
		keyStorePassword = { keystorePassword.value.toCharArray() },
		privateKeyPassword = { privateKeyPassword.value.toCharArray() },
	) {
		port = tls.port
		this.host = host
		enabledProtocols = tls.enabledProtocols
	}
}

/**
 * Add the connectors of direct TLS to this engine configuration, both bound to [ListenConfig.host]:
 * the one [tlsConnector] adds for [tls], and a plain HTTP connector on [ListenConfig.port]. On the
 * plain one, [configureHttpsRedirect] answers only the health check and redirects every other
 * request to HTTPS, so a probe such as the container image's `HEALTHCHECK` needs no TLS.
 *
 * Ktor runs this while it creates the server, before the application module, so a `tls` block that
 * [requireServerKey] refuses stops the server before it has begun any work.
 *
 * @param listen The `listen` block of `server.yml`, whose port has to differ from [TlsConfig.port],
 *   as [validateTlsConfig] checks.
 * @param tls The `tls` block of `server.yml`.
 * @param keyStore The keystore that holds the server's key.
 * @param keystorePassword The password of [keyStore].
 * @param privateKeyPassword The password of the key.
 */
internal fun ApplicationEngine.Configuration.directTlsConnectors(
	listen: ListenConfig,
	tls: TlsConfig,
	keyStore: KeyStore,
	keystorePassword: Sensitive<String>,
	privateKeyPassword: Sensitive<String>,
) {
	requireServerKey(tls, keyStore, privateKeyPassword)
	tlsConnector(tls, listen.host, keyStore, keystorePassword, privateKeyPassword)
	connector {
		port = listen.port
		host = listen.host
	}
}

/**
 * Check that [keyStore] holds a private key under [TlsConfig.keyAlias] and that [privateKeyPassword] opens it.
 *
 * Netty reads the key only when it opens the ports, after the application module, and says nothing of the setting that
 * is wrong.
 *
 * @throws IllegalArgumentException when it does not, naming the setting to change.
 */
private fun requireServerKey(tls: TlsConfig, keyStore: KeyStore, privateKeyPassword: Sensitive<String>) {
	val key = try {
		keyStore.getKey(tls.keyAlias, privateKeyPassword.value.toCharArray())
	} catch (e: UnrecoverableKeyException) {
		throw IllegalArgumentException(
			"The password of the private key '${tls.keyAlias}' in tls.keystorePath '${tls.keystorePath}' is wrong. " +
				"Set ${ServerSecrets.TLS_PRIVATE_KEY_PASSWORD_ENV}, which is needed when the key has another " +
				"password than the keystore.",
			e,
		)
	}
	require(key is PrivateKey) {
		"tls.keyAlias '${tls.keyAlias}' names no private key in tls.keystorePath '${tls.keystorePath}'. The keystore " +
			"holds these: ${keyStore.aliases().toList().filter(keyStore::isKeyEntry).joinToString().ifEmpty { "none" }}."
	}
}

/**
 * Configure the full application module with the given [ServerConfig] and resolved
 * [ServerSecrets].
 *
 * Whatever can refuse the configuration comes first: the validators, the policy file, and
 * [configureAuthentication], which reads the JWT secret and asks every provider for its discovery
 * document. Only then does the server change its trust folder ([reconcileTrustIfConfigured]), which can
 * still refuse an entry of the policy, and start its background work last. The sessions database is
 * opened before the rest of that work, since a server that cannot open it does not start either. The
 * ports open after the module, so no request comes before any of this.
 *
 * @param serverConfig Server configuration instance.
 * @param secrets Secret values resolved from environment variables. Tests inject an
 *   explicit instance; production callers obtain it from [ServerSecrets.resolveFromEnv].
 * @param httpClientEngine Test-only outbound-HTTP engine override (a `MockEngine` IdP), threaded to
 *   [configureKoin]; `null` in production.
 */
fun Application.moduleWith(serverConfig: ServerConfig, secrets: ServerSecrets, httpClientEngine: HttpClientEngine? = null) {
	validateAuthConfig(serverConfig.auth)
	val parsedProxy = validateProxyConfig(serverConfig.proxy)
	val corsConfig = validateCorsConfig(serverConfig.cors)
	validateTransportSecurity(serverConfig)
	validateTlsConfig(serverConfig)
	validateOperationsConfig(serverConfig.operations)
	validateRateLimitConfig(serverConfig.rateLimiting)
	validateDocumentRequestsConfig(serverConfig.documentRequests)
	validateOutboundProxyConfig(serverConfig.outboundProxy)
	serverConfig.operations.signingKeystorePath?.let { path ->
		require(File(path).isFile) {
			"operations.signingKeystorePath '$path' does not exist or is not a regular file. " +
				"Point it at the server's PKCS#12 signing keystore."
		}
		logger.info { "Signing key source: file keystore at $path" }
	}
	val signingConfig = SigningConfigLoader().load(serverConfig.signingConfigFile)
	configureUnreadAnswers()
	configureUnreadBodies()
	configureKoin(serverConfig, secrets, signingConfig, httpClientEngine)
	configureDefaultHeaders(
		hstsConfig = serverConfig.tls?.hsts,
		terminatesTls = serverConfig.tls != null && !parsedProxy.enabled,
	)
	configureSerialization()
	configureRequestBodyLimit(requestBodyLimit(serverConfig.maxFileSize))
	configureStatusPages(development = serverConfig.development)
	configureCallId()
	configureCallLogging()
	configureAutoHeadResponse()
	configureCors(corsConfig, tlsEnabled = serverConfig.tls != null || parsedProxy.enabled)
	configureForwardedHeaders(parsedProxy)
	configureHttpsRedirect(serverConfig)
	configureRateLimiting(serverConfig.rateLimiting)

	val authConfig = serverConfig.auth
	val externalUrl = if (authConfig != null) resolveExternalUrl(serverConfig) else ""
	val secureCookies = serverConfig.tls != null || parsedProxy.enabled
	configureAuthentication(authConfig, externalUrl, secureCookies)
	configureFormPostCallbacks(authConfig, externalUrl)
	configureRouting(authConfig, serverConfig.rateLimiting, secureCookies)

	if (authConfig?.enabled == true) {
		if (authConfig.providers.isEmpty()) {
			logger.warn {
				"⚠️  auth.enabled is true but no auth providers are configured — all API calls will be rejected with 401"
			}
		} else {
			logger.info {
				"Authentication ENABLED — providers: ${authConfig.providers.joinToString { it.name }}"
			}
		}
	} else if (authConfig != null && authConfig.providers.isNotEmpty()) {
		logger.info {
			"Authentication DISABLED (auth.enabled: false) — providers listed but not set up: " +
					authConfig.providers.joinToString { it.name }
		}
	}

	shortenedAccessTokenWarning(authConfig)?.let { warning -> logger.warn { warning } }

	unusedTlsBlockNotice(serverConfig)?.let { notice -> logger.info { notice } }

	logger.info { "Allowed operations: ${serverConfig.operations.allowed.joinToString { it.name }}" }

	if (AllowedOperation.SIGN in serverConfig.operations.allowed && authConfig?.enabled != true) {
		logger.warn {
			"⚠️  SIGN operation is enabled WITHOUT authentication — all configured signing " +
					"certificates are accessible to any network-reachable client. " +
					"Set auth.enabled: true or restrict access with operations.certificateAliases."
		}
	}

	val unsatisfiableTargets = unsatisfiableSigningTargets(serverConfig.operations, signingConfig)
	if (unsatisfiableTargets.isNotEmpty()) {
		logger.warn {
			"⚠️  SIGN is enabled but TIMESTAMP is not — the following signing targets require an " +
					"RFC 3161 timestamp and will reject every sign request with TIMESTAMP_NOT_ALLOWED: " +
					"${unsatisfiableTargets.joinToString()}. Enable the TIMESTAMP operation, or lower " +
					"their signature level to PADES_BASELINE_B."
		}
	}

	timestampPasswordInClearWarnings(signingConfig).forEach { warning -> logger.warn { warning } }

	if (serverConfig.operations.certificateAliases != null) {
		logger.info {
			"Certificate alias allowlist: ${serverConfig.operations.certificateAliases.joinToString()}"
		}
	}

	serverConfig.outboundProxy?.let { proxy ->
		logger.info {
			"Online requests go through the proxy ${proxy.toHttpProxyConfig(null).hostAndPort()}" +
				(proxy.username?.let { " as $it" } ?: "")
		}
	}

	if (serverConfig.aia.allowPrivateAddresses) {
		logger.warn {
			"⚠️  aia.allowPrivateAddresses is true — the certificates in a document sent to this server " +
					"can make it download from loopback, private-network and link-local addresses."
		}
	}

	reconcileTrustIfConfigured(serverConfig, signingConfig)
	if (backgroundServicesEnabled()) {
		launchSessionStorePruneIfNeeded(serverConfig.auth)
		launchPkcs11WarmupIfNeeded(serverConfig)
		launchTrustedListRefreshIfNeeded(serverConfig)
		attachPkcs11CacheInvalidatorIfNeeded(serverConfig)
	}
}

/**
 * Whether the background warmup/refresh services should start at boot.
 *
 * Production defaults to enabled. Tests pass `-Domnisign.backgroundServices=off` so the suite
 * never reaches out to live trusted-list (LOTL) endpoints: those fetches are slow and
 * network-flaky, and the blocking downloads they spawn do not honor coroutine cancellation, so
 * across hundreds of `testApplication` boots they accumulate and exhaust the test JVM heap.
 *
 * @return `true` unless the `omnisign.backgroundServices` system property is set to `off`.
 */
private fun backgroundServicesEnabled(): Boolean =
	System.getProperty("omnisign.backgroundServices", "on") != "off"

/**
 * Configure the full application module with default [ServerConfig].
 *
 * This overload is primarily used by `testApplication` and by the embedded server
 * when no external [ServerConfig] customization is required beyond the YAML file.
 *
 * @param serverConfig Server configuration; defaults to [ServerConfig] with built-in values.
 * @param secrets Resolved env-var secrets. Defaults to [ServerSecrets.resolveFromEnv]; tests
 *   typically supply an explicit instance with literal test values so they do not need to
 *   set process-wide env vars before each run.
 * @param httpClientEngine Test-only override for the server's outbound HTTP-client engine, letting a
 *   test substitute a `MockEngine` for the IdP so the OIDC callback's token-exchange → UserInfo hop
 *   runs end-to-end; `null` (production) uses the
 *   [OutboundHttpEngine][cz.pizavo.omnisign.auth.OutboundHttpEngine].
 */
fun Application.module(
	serverConfig: ServerConfig = ServerConfig(),
	secrets: ServerSecrets = ServerSecrets.resolveFromEnv(serverConfig),
	httpClientEngine: HttpClientEngine? = null,
) {
	moduleWith(serverConfig, secrets, httpClientEngine)
}

/**
 * Install Koin DI with shared and server-specific modules. [httpClientEngine], when non-null,
 * overrides the outbound HTTP client's engine so tests can inject a `MockEngine` IdP.
 */
fun Application.configureKoin(serverConfig: ServerConfig, secrets: ServerSecrets, signingConfig: AppConfig, httpClientEngine: HttpClientEngine? = null) {
	install(Koin) {
		modules(
			appModule,
			jvmRepositoryModule,
			serverModule(serverConfig, secrets, signingConfig, httpClientEngine),
		)
	}
}

/**
 * Reconcile the server's trust directory from the `signing.yml` `trustedCertificates` references,
 * synchronously at boot so requests never see a partially-provisioned trust set.
 *
 * Skipped when no signing policy file is configured — there is no declarative trust to provision,
 * and the trust directory is left untouched. A fatal reconcile condition (integrity mismatch,
 * unresolvable reference, malformed entry) throws out of [TrustReconciler.reconcile], aborting
 * startup.
 *
 * @param serverConfig Current server configuration.
 * @param signingConfig Provider signing/validation policy resolved from signing.yml.
 */
private fun Application.reconcileTrustIfConfigured(serverConfig: ServerConfig, signingConfig: AppConfig) {
	val signingFile = serverConfig.signingConfigFile ?: return
	val baseDir = File(signingFile).absoluteFile.parentFile?.toPath() ?: Path.of(".").toAbsolutePath()
	val reconciler: TrustReconciler = get()
	runBlocking { reconciler.reconcile(signingConfig, baseDir) }
}

/**
 * Attach the PKCS#11 cache invalidator when [AllowedOperation.SIGN] is enabled.
 *
 * Resolves [Pkcs11CacheInvalidator] from Koin so its lazy `single` definition is
 * instantiated, which in turn starts its background subscription to
 * [cz.pizavo.omnisign.data.service.PcscMonitorService.events].  The invalidator
 * clears the discoverer's caches in response to card insertion / removal and
 * reader (un)plug events, ensuring the next certificate-discovery call sees
 * fresh hardware state without waiting for the cache TTL to elapse.
 *
 * Skipped when `SIGN` is not allowed because PKCS#11 discovery is gated behind it
 * and the cache would never be consulted anyway.
 *
 * @param serverConfig Current server configuration.
 */
private fun Application.attachPkcs11CacheInvalidatorIfNeeded(serverConfig: ServerConfig) {
	if (AllowedOperation.SIGN !in serverConfig.operations.allowed) {
		logger.debug { "SIGN operation not enabled — skipping PKCS#11 cache invalidator" }
		return
	}

	val invalidator: Pkcs11CacheInvalidator = get()
	val pcscMonitor: PcscMonitorService = get()
	logger.debug { "PKCS#11 cache invalidator attached (${invalidator::class.simpleName})" }

	monitor.subscribe(ApplicationStopping) {
		invalidator.close()
		pcscMonitor.close()
	}
}

/**
 * Launch a background PKCS#11 warmup cycle when [AllowedOperation.SIGN] is enabled.
 *
 * Signing requires PKCS#11 token discovery to list available certificates.  The warmup
 * probes each candidate PKCS#11 library in a subprocess, once more for a library whose probe
 * timed out, and fills the probe cache that the certificate listing reads.  It is started
 * through [Pkcs11WarmupService.launchIn], which opens its discovery bracket at once, so that a
 * certificate request that arrives before the warmup's coroutine runs waits for it.
 *
 * When `SIGN` is not in [OperationsConfig.allowed][cz.pizavo.omnisign.config.OperationsConfig.allowed],
 * warmup is skipped entirely because the certificate discovery route (`GET /api/v1/certificates`)
 * is gated behind `SIGN` and will never be invoked.
 *
 * The warmup applies the signing policy's `pkcs11ProbeTimeoutSeconds` before it probes, so the
 * policy's timeout holds from startup, not only from the first rediscovery. A warmup that fails is
 * logged as a warning; one that the server's stopping cancels ends quietly.
 *
 * @param serverConfig Current server configuration.
 */
private fun Application.launchPkcs11WarmupIfNeeded(serverConfig: ServerConfig) {
	if (AllowedOperation.SIGN !in serverConfig.operations.allowed) {
		logger.debug { "SIGN operation not enabled — skipping PKCS#11 warmup" }
		return
	}

	val warmupService: Pkcs11WarmupService = get()
	val configRepo: ConfigRepository = get()

	warmupService.launchIn(this + Dispatchers.IO) { configRepo.getCurrentConfig() }
}

/**
 * Launch the process-global trusted-list warmup and refresh cycle on a background
 * coroutine, so the EU LOTL is parsed once at boot and refreshed coherently on the
 * configured interval rather than on a validation/signing request's critical path.
 *
 * Skipped when neither `VALIDATE` nor `SIGN` is allowed (a `TIMESTAMP`-only server
 * never builds a trust chain), mirroring [launchPkcs11WarmupIfNeeded]'s gating.
 *
 * The cycle runs until the server stops, whose cancellation ends it quietly. It goes on after a
 * warmup or a refresh that fails; should it stop all the same, that is logged as a warning
 * ([runBackgroundStep]), and a list not loaded yet is still loaded on first use.
 *
 * @param serverConfig Current server configuration.
 */
private fun Application.launchTrustedListRefreshIfNeeded(serverConfig: ServerConfig) {
	val needsTrust = AllowedOperation.VALIDATE in serverConfig.operations.allowed ||
			AllowedOperation.SIGN in serverConfig.operations.allowed
	if (!needsTrust) {
		logger.debug { "Neither VALIDATE nor SIGN enabled — skipping trusted-list refresh cycle" }
		return
	}

	val scheduler: TrustedListRefreshScheduler = get()
	launch(Dispatchers.IO) {
		runBackgroundStep(
			onFailure = { e ->
				logger.warn(e) {
					"Trusted-list refresh cycle stopped — the trusted lists are not refreshed again until the " +
							"server restarts; one not loaded yet is still loaded when it is first needed"
				}
			},
		) {
			logger.info { "Launching trusted-list background warmup and refresh cycle" }
			scheduler.run()
		}
	}
}

/**
 * Launch a background coroutine that periodically deletes expired rows from the four session
 * stores (refresh tokens, hand-off codes, in-flight login requests, PKCE verifiers).
 *
 * Expiry is already enforced lazily — every store's `consume` rejects a row whose timestamp
 * has passed — so this cycle is about disk, not correctness: without it, abandoned flows and
 * sessions that expire without an explicit logout would accumulate rows forever over a long
 * uptime. It prunes once at boot (draining whatever the previous run left behind across a
 * deploy) and then on [SESSION_STORE_PRUNE_INTERVAL]. A sweep that fails is logged and retried at
 * the next one; the server's stopping ends the cycle quietly ([runBackgroundStep]).
 *
 * Skipped entirely while authentication is off, with [authConfig] `null` or setting
 * `enabled: false`: no session row is then ever written, and resolving the stores here would
 * defeat their laziness by creating the SQLite file on a deployment that never needs it. Its
 * caller also skips it in tests, which run with background services off (see
 * [backgroundServicesEnabled]).
 *
 * @param authConfig Root authentication configuration, or `null` when the server configuration
 *   has none.
 * @return The prune cycle's job, or `null` when authentication is off and none was started.
 */
internal fun Application.launchSessionStorePruneIfNeeded(authConfig: cz.pizavo.omnisign.config.AuthConfig?): Job? {
	if (authConfig?.enabled != true) {
		logger.debug { "Auth not enabled — skipping session-store prune cycle" }
		return null
	}

	val refreshTokenStore: RefreshTokenStore = get()
	val pkceVerifierStore: PkceVerifierStore = get()
	val handoffCodeStore: HandoffCodeStore = get()
	val loginRequestStore: LoginRequestStore = get()

	return launch(Dispatchers.IO) {
		while (isActive) {
			runBackgroundStep(
				onFailure = { e ->
					logger.warn(e) { "Session-store prune cycle failed — expired rows will be retried next cycle" }
				},
			) {
				val pruned = refreshTokenStore.pruneExpired() +
						handoffCodeStore.pruneExpired() +
						loginRequestStore.pruneExpired() +
						pkceVerifierStore.pruneExpired()
				if (pruned > 0) {
					logger.debug { "Session-store prune removed $pruned expired row(s)" }
				}
			}
			delay(SESSION_STORE_PRUNE_INTERVAL)
		}
	}
}

/**
 * How often the session-store prune cycle runs after its initial boot-time sweep.
 *
 * One hour — the rows it removes are already inert (expired rows can never be consumed), so the
 * only thing a longer interval costs is a little disk between sweeps, and a shorter one would
 * add wake-ups that buy nothing. An hour keeps the four small session tables from drifting far
 * past their live working set on a long-running server.
 */
private val SESSION_STORE_PRUNE_INTERVAL = 1.hours

/**
 * Load a JKS or PKCS#12 keystore from the filesystem.
 *
 * @param path Absolute path to the keystore file.
 * @param password Keystore password.
 * @return Loaded [KeyStore].
 */
internal fun loadKeyStore(path: String, password: Sensitive<String>): KeyStore {
	val file = File(path)
	require(file.isFile) { "Keystore file not found: $path" }

	val type = if (path.endsWith(".p12") || path.endsWith(".pfx")) "PKCS12" else "JKS"
	val keyStore = KeyStore.getInstance(type)
	file.inputStream().use { keyStore.load(it, password.value.toCharArray()) }
	return keyStore
}


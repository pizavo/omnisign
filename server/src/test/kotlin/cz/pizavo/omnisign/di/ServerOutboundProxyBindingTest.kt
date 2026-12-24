package cz.pizavo.omnisign.di

import cz.pizavo.omnisign.auth.FakeProviderProxy
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OutboundProxyConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.data.repository.OutboundHttpClient
import cz.pizavo.omnisign.data.repository.OutboundHttpRequest
import cz.pizavo.omnisign.data.repository.OutboundProxyException
import cz.pizavo.omnisign.data.repository.ProxyLoginGuard
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.koin.core.Koin
import org.koin.dsl.koinApplication

/**
 * Verifies that the configuration the server's DI graph hands to every operation carries the
 * `outboundProxy` of `server.yml` as its global proxy, with the password the environment supplies
 * held in memory, and no proxy without that block. The [OutboundHttpClient] of the graph, which reaches the
 * identity providers, goes through the same proxy and heeds what the rest of the server learns about its login.
 */
class ServerOutboundProxyBindingTest : FunSpec({

	val signingConfig = AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA384))

	/** Run [block] with the graph of a server with this [outboundProxy] and [password]. */
	fun <T> withGraph(outboundProxy: OutboundProxyConfig?, password: Sensitive<String>?, block: (Koin) -> T): T {
		val serverConfig = ServerConfig(
			listen = ListenConfig(host = "127.0.0.1"),
			cors = CorsConfig(allowedOrigins = listOf("*")),
			outboundProxy = outboundProxy,
		)
		val secrets = ServerSecrets(
			jwtSecret = null,
			tlsKeystorePassword = null,
			tlsPrivateKeyPassword = null,
			signingKeystorePassword = null,
			oidcClientSecrets = emptyMap(),
			outboundProxyPassword = password,
		)
		val application = koinApplication {
			modules(appModule, jvmRepositoryModule, serverModule(serverConfig, secrets, signingConfig))
		}
		try {
			return block(application.koin)
		} finally {
			application.close()
		}
	}

	/** The configuration the server's [ConfigRepository] holds for [outboundProxy] and [password]. */
	fun serverConfiguration(outboundProxy: OutboundProxyConfig?, password: Sensitive<String>?): AppConfig =
		withGraph(outboundProxy, password) { runBlocking { it.get<ConfigRepository>().getCurrentConfig() } }

	test("the outboundProxy block becomes the global proxy, its password held in memory") {
		val outboundProxy = OutboundProxyConfig(
			host = "proxy.example",
			port = 3128,
			username = "alice",
			bypassHosts = listOf("localhost"),
		)

		val config = serverConfiguration(outboundProxy, Sensitive("s3cret"))

		config.global.proxy shouldBe HttpProxyConfig(
			host = "proxy.example",
			port = 3128,
			username = "alice",
			bypassHosts = listOf("localhost"),
			runtimePassword = Sensitive("s3cret"),
		)
		config.global.proxy?.credentialKey.shouldBeNull()
		config.global.defaultHashAlgorithm shouldBe HashAlgorithm.SHA384
	}

	test("without an outboundProxy block the configuration names no proxy") {
		serverConfiguration(null, null).global.proxy.shouldBeNull()
	}

	test("a login the proxy refused to the requests to the identity providers is withheld from every other request") {
		val request = OutboundHttpRequest(
			method = "GET",
			url = "https://${FakeProviderProxy.PROVIDER}/jwks",
			connectTimeoutMillis = 5_000,
			responseTimeoutMillis = 10_000,
		)
		FakeProviderProxy(credentials = "alice:another") { null }.use { proxy ->
			val outboundProxy = OutboundProxyConfig(proxy.host, proxy.port, username = "alice")
			withGraph(outboundProxy, Sensitive("s3cret")) { koin ->
				shouldThrow<OutboundProxyException> { koin.get<OutboundHttpClient>().newCall(request).execute() }
				val logins = proxy.seen.count { "Proxy-Authorization" in it }

				val configuration = runBlocking { koin.get<ConfigRepository>().getCurrentConfig() }
				val another = OutboundHttpClient(configuration.global.proxy, koin.get<ProxyLoginGuard>())
				shouldThrow<OutboundProxyException> { another.newCall(request).execute() }

				logins shouldBe 1
				proxy.seen.count { "Proxy-Authorization" in it } shouldBe 1
			}
		}
	}
})

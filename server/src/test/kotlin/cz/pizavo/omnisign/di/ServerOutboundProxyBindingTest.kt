package cz.pizavo.omnisign.di

import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OutboundProxyConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.value.Sensitive
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import org.koin.dsl.koinApplication

/**
 * Verifies that the configuration the server's DI graph hands to every operation carries the
 * `outboundProxy` of `server.yml` as its global proxy, with the password the environment supplies
 * held in memory, and no proxy without that block.
 */
class ServerOutboundProxyBindingTest : FunSpec({

	val signingConfig = AppConfig(global = GlobalConfig(defaultHashAlgorithm = HashAlgorithm.SHA384))

	/** The configuration the server's [ConfigRepository] holds for [outboundProxy] and [password]. */
	fun serverConfiguration(outboundProxy: OutboundProxyConfig?, password: Sensitive<String>?): AppConfig {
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
			return runBlocking { application.koin.get<ConfigRepository>().getCurrentConfig() }
		} finally {
			application.close()
		}
	}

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
})

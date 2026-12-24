package cz.pizavo.omnisign.di

import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.data.repository.RevocationDownloadLimits
import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.koin.dsl.koinApplication

/**
 * Verifies which [RevocationDownloadLimits] each DI graph hands to the DSS service factory: the server's are
 * for documents that anyone may send, those of the desktop app and the CLI for the user's own.
 */
class ServerRevocationDownloadLimitsBindingTest : FunSpec({

	test("the desktop and CLI graph has the limits for the user's own documents") {
		val application = koinApplication { modules(appModule, jvmRepositoryModule) }
		try {
			application.koin.get<RevocationDownloadLimits>() shouldBe RevocationDownloadLimits.FOR_OWN_DOCUMENTS
		} finally {
			application.close()
		}
	}

	test("the server's graph has the limits for documents that anyone may send") {
		val secrets = ServerSecrets(
			jwtSecret = null,
			tlsKeystorePassword = null,
			tlsPrivateKeyPassword = null,
			signingKeystorePassword = null,
			oidcClientSecrets = emptyMap(),
		)
		val serverConfig = ServerConfig(
			listen = ListenConfig(host = "127.0.0.1"),
			cors = CorsConfig(allowedOrigins = listOf("*")),
		)
		val application = koinApplication {
			modules(
				appModule,
				jvmRepositoryModule,
				serverModule(serverConfig, secrets, AppConfig(global = GlobalConfig())),
			)
		}
		try {
			application.koin.get<RevocationDownloadLimits>() shouldBe RevocationDownloadLimits.FOR_ANYONES_DOCUMENTS
		} finally {
			application.close()
		}
	}
})

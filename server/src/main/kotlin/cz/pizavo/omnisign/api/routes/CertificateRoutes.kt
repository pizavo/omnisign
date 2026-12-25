package cz.pizavo.omnisign.api.routes

import arrow.core.getOrElse
import cz.pizavo.omnisign.api.allowedBy
import cz.pizavo.omnisign.api.exception.OperationException
import cz.pizavo.omnisign.api.logLine
import cz.pizavo.omnisign.api.requireOperation
import cz.pizavo.omnisign.api.shownToClients
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.ServerSecrets
import cz.pizavo.omnisign.domain.repository.CertificateDiscoveryResult
import cz.pizavo.omnisign.domain.usecase.ListCertificatesUseCase
import cz.pizavo.omnisign.domain.usecase.ListKeystoreCertificatesUseCase
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.ktor.ext.inject

private val logger = KotlinLogging.logger {}

/**
 * Mount certificate discovery routes under `/api/v1/certificates`.
 *
 * `GET /api/v1/certificates` is gated behind [AllowedOperation.SIGN] because it reveals
 * which signing certificates are installed on the server. The response includes signing-capable
 * certificates filtered by
 * [OperationsConfig.certificateAliases][cz.pizavo.omnisign.config.OperationsConfig.certificateAliases]
 * (when set), plus any per-token warnings and locked-token entries from the discovery process.
 *
 * Why a token failed is logged at WARN level, once for each warning of an answer ([logLine]), and sent
 * only in [development][cz.pizavo.omnisign.config.ServerConfig.development] mode ([shownToClients]).
 *
 * The certificates come from the one source that `POST /api/v1/sign` signs with:
 * - **File keystore** — when
 *   [OperationsConfig.signingKeystorePath][cz.pizavo.omnisign.config.OperationsConfig.signingKeystorePath]
 *   is configured, every sign request signs from that PKCS#12 keystore (the server's own signing
 *   identity) and finds no other alias, so the listing holds its certificates alone, enumerated via
 *   [ListKeystoreCertificatesUseCase] with the password from `OMNISIGN_SIGNING_KEYSTORE_PASSWORD`,
 *   and no warnings or locked tokens. Tokens are not looked for: a certificate on one could not sign,
 *   and a discovery that fails could not break the listing. Without the keystore's certificates, a
 *   file-keystore server would sign fine through `/api/v1/sign` yet expose no selectable certificate
 *   here, leaving remote clients (the web app) with an empty picker.
 * - **Token discovery** — otherwise, PKCS#11 and OS-store certificates via [ListCertificatesUseCase].
 *   This is empty on a headless server with no hardware tokens.
 *
 * Certificate discovery is not profile-scoped — available certificates depend only on the
 * server's hardware, software token, and file-keystore configuration, not on the active profile.
 * The [OperationsConfig.certificateAliases][cz.pizavo.omnisign.config.OperationsConfig.certificateAliases]
 * allow-list is applied to either source alike ([allowedBy]).
 *
 * Either source blocks while the server talks to its tokens or reads the keystore, so discovery runs
 * on [Dispatchers.IO], off the engine's call threads.
 */
fun Route.certificateRoutes() {
	val listCertificatesUseCase by inject<ListCertificatesUseCase>()
	val listKeystoreCertificatesUseCase by inject<ListKeystoreCertificatesUseCase>()
	val serverConfig by inject<ServerConfig>()
	val secrets by inject<ServerSecrets>()

	get("/api/v1/certificates") {
		if (!call.requireOperation(AllowedOperation.SIGN, serverConfig)) return@get

		val keystorePath = serverConfig.operations.signingKeystorePath
		val listed = if (keystorePath != null) {
			val keystoreCertificates = withContext(Dispatchers.IO) {
				listKeystoreCertificatesUseCase(keystorePath, secrets.signingKeystorePassword)
			}.getOrElse { throw OperationException(it) }
			CertificateDiscoveryResult(certificates = keystoreCertificates)
		} else {
			withContext(Dispatchers.IO) { listCertificatesUseCase(promptForLocked = false) }
				.getOrElse { throw OperationException(it) }
		}

		val allowedAliases = serverConfig.operations.certificateAliases
		val response = if (allowedAliases != null) {
			listed.copy(certificates = listed.certificates.allowedBy(allowedAliases))
		} else {
			listed
		}
		response.tokenWarnings.forEach { warning -> logger.warn { warning.logLine() } }
		call.respond(response.shownToClients(serverConfig.development))
	}
}

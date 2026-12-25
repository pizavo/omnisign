package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.model.responses.LoginRefusal
import cz.pizavo.omnisign.auth.LoginRequest
import cz.pizavo.omnisign.auth.acceptLoginState
import cz.pizavo.omnisign.auth.returnRefusedLogin
import cz.pizavo.omnisign.auth.takeLoginRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.RouteScopedPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.hooks.CallFailed
import kotlinx.coroutines.CancellationException

private val logger = KotlinLogging.logger {}

/**
 * The plugin that ends a login which fails with an exception nobody foresaw as a refused one: the browser goes back to
 * the app that started the login, with [LoginRefusal.OAUTH_FAILED], where it would otherwise stay on the JSON of
 * [configureStatusPages]' `500 INTERNAL_ERROR`. The exception is logged here with its stack trace.
 *
 * Both legs of a login need it: the redirect, which stores the login before it sends the browser to the identity
 * provider, and the callback. It covers all that they run, Ktor's code exchange and the hooks
 * [configureAuthentication] gives it as well as the route's handler.
 *
 * Whatever it cannot return goes on to [configureStatusPages], which logs and answers it: a login that asks for no
 * hand-off or is to return to a page the list lacks, a callback that [acceptLoginState] has not accepted, as nobody
 * knows whose login it is, and a call that has been answered already. A cancelled call stays cancelled.
 *
 * Install it on the route **around** the `authenticate { }` block.
 *
 * @param providerName The provider's configured name, for the log.
 * @param allowedRedirectUris The operator's `auth.allowedRedirectUris`.
 * @param loginRequest Gives what the app asked for when it started the login: at the redirect the call's own query
 *   says it ([requestedLoginHandoff]), and for the callback the database holds it ([takeLoginRequest]). It is asked
 *   only when a login fails, so mounting the route does not open the database.
 */
internal fun failedLoginReturn(
	providerName: String,
	allowedRedirectUris: List<String>,
	loginRequest: suspend ApplicationCall.() -> LoginRequest?,
): RouteScopedPlugin<Unit> =
	createRouteScopedPlugin("FailedLoginReturn") {
		on(CallFailed) { call, cause ->
			if (cause is CancellationException || call.response.isSent) throw cause
			val returned = try {
				call.returnRefusedLogin(call.loginRequest(), LoginRefusal.OAUTH_FAILED, allowedRedirectUris)
			} catch (e: CancellationException) {
				throw e
			} catch (_: Exception) {
				false
			}
			if (returned) {
				logger.error(cause) { "A login through provider '$providerName' failed on an unexpected error" }
			}
		}
	}

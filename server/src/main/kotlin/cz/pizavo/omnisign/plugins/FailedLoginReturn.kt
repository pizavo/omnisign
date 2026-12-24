package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.model.responses.LoginRefusal
import cz.pizavo.omnisign.auth.LoginRequestStore
import cz.pizavo.omnisign.auth.acceptLoginState
import cz.pizavo.omnisign.auth.returnRefusedLogin
import cz.pizavo.omnisign.auth.takeLoginRequest
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.server.application.RouteScopedPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.hooks.CallFailed
import kotlinx.coroutines.CancellationException

private val logger = KotlinLogging.logger {}

/**
 * The plugin that ends a login whose callback fails with an exception nobody foresaw as a refused one: the browser
 * goes back to the app that started the login, with [LoginRefusal.OAUTH_FAILED], where it would otherwise stay on
 * the JSON of [configureStatusPages]' `500 INTERNAL_ERROR`. The exception is logged here with its stack trace.
 *
 * It covers all that a callback runs, Ktor's code exchange and the hooks [configureAuthentication] gives it as well
 * as the route's handler.
 *
 * Whatever it cannot return goes on to [configureStatusPages], which logs and answers it: a login that was started
 * without a hand-off or is to return to a page the list lacks, a callback that [acceptLoginState] has not accepted,
 * as nobody knows whose login it is, and a call that has been answered already. A cancelled call stays cancelled.
 *
 * Install it on the route **around** the callback's `authenticate { }` block.
 *
 * @param providerName The provider's configured name, for the log.
 * @param allowedRedirectUris The operator's `auth.allowedRedirectUris`.
 * @param loginRequestStore Gives the store that holds what the app asked for when it started the login. It is asked
 *   for the store only when a login fails, so mounting the route does not open the database.
 */
internal fun failedLoginReturn(
	providerName: String,
	allowedRedirectUris: List<String>,
	loginRequestStore: () -> LoginRequestStore,
): RouteScopedPlugin<Unit> =
	createRouteScopedPlugin("FailedLoginReturn") {
		on(CallFailed) { call, cause ->
			if (cause is CancellationException || call.response.isSent) throw cause
			val returned = try {
				val request = call.takeLoginRequest(loginRequestStore())
				call.returnRefusedLogin(request, LoginRefusal.OAUTH_FAILED, allowedRedirectUris)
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

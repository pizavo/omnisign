package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.auth.isRedirectUriAllowed
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.Hook
import io.ktor.server.application.RouteScopedPlugin
import io.ktor.server.application.call
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.isHandled
import io.ktor.server.response.respond

private val logger = KotlinLogging.logger {}

/**
 * The most characters of a refused `returnTo` that go to the log. Anyone may send one of any length.
 */
private const val MAX_LOGGED_RETURN_TO_LENGTH = 200

/**
 * Characters that could break a log line in two or disguise what it says: control, formatting and
 * unassigned ones, and the Unicode line and paragraph separators.
 */
private val UNPRINTABLE = Regex("[\\p{C}\\p{Zl}\\p{Zp}]")

/**
 * Runs a handler in Ktor's `Validators` phase, where rate limiting and authentication act too. In
 * that phase the plugins of an outer route act before those of a route inside it, so a route that
 * stands between a rate-limited one and its `authenticate { }` block has its handler run after the
 * former and before the latter.
 */
private val VALIDATORS = object : Hook<suspend (ApplicationCall) -> Unit> {
	override fun install(pipeline: ApplicationCallPipeline, handler: suspend (ApplicationCall) -> Unit) {
		pipeline.intercept(ApplicationCallPipeline.Validators) { handler(call) }
	}
}

/**
 * The plugin that refuses to start a login whose [RETURN_TO_PARAMETER] is not one of
 * [allowedRedirectUris], with the `400 REDIRECT_URI_NOT_ALLOWED` its callback would end with.
 *
 * The callback checks the address again before it sends the browser there. Checked here as well, a
 * front-end with the wrong URL learns it before its user signs in at the identity provider for
 * nothing, and the `login_requests` table holds no address a stranger made up.
 *
 * Install it on the route **around** the `authenticate { }` block that starts the login. Inside the
 * block it would act too late: Ktor has then stored the login and sent the browser on its way. The
 * callback needs it as well as the redirect leg, because Ktor also starts a login there when the
 * browser brings no `code`.
 *
 * A blank address counts as none, as it does when the login is stored.
 *
 * @param allowedRedirectUris The operator's `auth.allowedRedirectUris`.
 */
internal fun loginReturnFilter(allowedRedirectUris: List<String>): RouteScopedPlugin<Unit> =
	createRouteScopedPlugin("LoginReturnFilter") {
		on(VALIDATORS) { call ->
			if (call.isHandled) return@on
			val returnTo = call.request.queryParameters[RETURN_TO_PARAMETER]?.takeIf { it.isNotBlank() } ?: return@on
			if (!isRedirectUriAllowed(returnTo, allowedRedirectUris)) call.refuseReturnTo(returnTo)
		}
	}

/**
 * Answer a login that asks to be returned to [returnTo], which `auth.allowedRedirectUris` does not
 * list, with `400 REDIRECT_URI_NOT_ALLOWED`, and log the address for the operator.
 */
internal suspend fun ApplicationCall.refuseReturnTo(returnTo: String) {
	logger.warn {
		"Refused a login hand-off to '${returnTo.take(MAX_LOGGED_RETURN_TO_LENGTH).replace(UNPRINTABLE, "?")}' — " +
			"not listed in auth.allowedRedirectUris. Either the front-end is configured with the wrong URL, or " +
			"someone is trying to have a hand-off code delivered to a page they control."
	}
	respond(
		HttpStatusCode.BadRequest,
		ApiError(
			error = "REDIRECT_URI_NOT_ALLOWED",
			message = "This server will not return a login to that address. Add it to " +
				"auth.allowedRedirectUris in server.yml if it is your front-end.",
		),
	)
}

package cz.pizavo.omnisign.plugins

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.ContentType
import io.ktor.server.application.RouteScopedPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.isHandled
import io.ktor.server.request.contentType

private val logger = KotlinLogging.logger {}

/**
 * The plugin that refuses a login callback which brings no `state`, or neither a `code` nor an `error`, as one whose
 * `state` is wrong is refused (see [respondLoginOver]).
 *
 * Ktor would take such a request for the start of a login, issue a `state` with its cookie and send the browser to the
 * identity provider, although the user has just come from there or was never on the way. A login starts at
 * `/auth/redirect` alone.
 *
 * The query has to bring them: a request that claims to carry a form is refused too, because Ktor would read them from
 * its body and, finding none there, start the login after all. A provider that returns with a form sends a `POST`,
 * which [configureFormPostCallbacks] turns into a `GET` with a query.
 *
 * Install it on the route **around** the callback's `authenticate { }` block.
 *
 * @param providerName The provider's configured name, for the log.
 */
internal fun loginCallbackFilter(providerName: String): RouteScopedPlugin<Unit> =
	createRouteScopedPlugin("LoginCallbackFilter") {
		on(VALIDATORS) { call ->
			if (call.isHandled) return@on
			val query = call.request.queryParameters
			val lack = when {
				call.request.contentType().match(ContentType.Application.FormUrlEncoded) -> "it claims to carry a form"
				"state" !in query -> "it brings no state"
				"code" !in query && "error" !in query -> "it brings neither a code nor an error"
				else -> return@on
			}
			logger.info { "Refused a login callback for provider '$providerName': $lack" }
			call.respondLoginOver()
		}
	}

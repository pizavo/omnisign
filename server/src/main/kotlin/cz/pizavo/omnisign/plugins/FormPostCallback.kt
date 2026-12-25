package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.config.AuthConfig
import cz.pizavo.omnisign.config.OidcProviderConfig
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.auth.OAuth2RequestParameters
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray

/**
 * Largest body, in bytes, that [configureFormPostCallbacks] reads from a callback. An identity
 * provider posts a code, a `state`, an id_token and the user's name there, a few kilobytes at most.
 */
private const val MAX_FORM_POST_CALLBACK_BYTES = 16L * 1024

/**
 * The parameters of a posted callback that [configureFormPostCallbacks] passes on: those Ktor's
 * OAuth provider reads at the callback.
 */
private val CALLBACK_PARAMETERS = listOf(
	OAuth2RequestParameters.Code,
	OAuth2RequestParameters.State,
	OAuth2RequestParameters.Error,
	OAuth2RequestParameters.ErrorDescription,
)

/**
 * Answer the `POST` with which an identity provider that returns with `response_mode=form_post`,
 * as Sign in with Apple does, brings the browser back to the callback, by sending the browser on to
 * the same callback with a `GET` (`303 See Other`). The `GET` carries the `code`, `state`, `error`
 * and `error_description` the provider posted, in its query, as every other provider sends them.
 *
 * The provider posts from its own site, and the callback could not take that `POST` itself:
 *
 * - CORS answers a request whose `Origin` it does not allow with `403`, before any route. The
 *   provider's site is not among `cors.allowedOrigins`, and listing it would let the provider's
 *   pages read this server's answers.
 * - A browser sends no `SameSite=Lax` cookie with a `POST` from another site, so the cookie that
 *   ties the login to the browser that started it would be missing (see
 *   [cz.pizavo.omnisign.auth.setLoginFlowCookie]), and the login refused.
 *
 * The `GET` that follows is a top-level navigation, which carries the `Lax` cookie and no
 * `Origin`, so the callback then checks the `state`, the cookie and the PKCE verifier before it
 * exchanges the code, as it does for every other provider. The id_token and the `user` the provider
 * posts are not passed on: the code exchange returns the id_token, and the `user` is signed by
 * nobody.
 *
 * The plugin acts in Ktor's `Plugins` phase, before CORS, which acts in the later `Validators`
 * phase, and it handles only a form-encoded `POST` to the callback of a provider whose preset
 * returns that way ([cz.pizavo.omnisign.config.SsoProviderPreset.formPostCallback]). It reads at
 * most [MAX_FORM_POST_CALLBACK_BYTES] of the body, and a longer one is answered
 * `413 Payload Too Large`, a form with a malformed `%` escape `400 Bad Request`, and one that does not
 * arrive in time `408 Request Timeout` (see [configureRequestBodyLimit]). It counts against no
 * rate-limit zone itself, since it runs before the routes, but the `GET` it leads to counts against
 * `auth`.
 *
 * @param config Root authentication configuration, or `null` when the server configuration has
 *   none. Nothing is installed while authentication is off or no provider returns this way.
 * @param externalUrl Base public URL of the server, as the OAuth2 redirect URIs are built from it,
 *   so that the `GET` goes to the callback the provider was given.
 */
fun Application.configureFormPostCallbacks(config: AuthConfig?, externalUrl: String = "") {
	val callbacks = config?.takeIf { it.enabled }?.providers.orEmpty()
		.filterIsInstance<OidcProviderConfig>()
		.filter { it.preset?.formPostCallback == true }
		.associate { "/auth/callback/${it.name}" to "$externalUrl/auth/callback/${it.name}" }
	if (callbacks.isEmpty()) return

	install(
		createApplicationPlugin("FormPostCallback") {
			onCall { call ->
				if (call.request.local.method != HttpMethod.Post) return@onCall
				val callback = callbacks[call.request.path()] ?: return@onCall
				if (!call.request.contentType().match(ContentType.Application.FormUrlEncoded)) return@onCall
				val form = call.receiveCallbackForm()
				val location = URLBuilder(callback).apply {
					CALLBACK_PARAMETERS.forEach { name -> form[name]?.let { parameters.append(name, it) } }
				}.buildString()
				call.response.header(HttpHeaders.Location, location)
				call.response.header(HttpHeaders.CacheControl, "no-store")
				call.respond(HttpStatusCode.SeeOther)
			}
		},
	)
}

/**
 * Read the form of a posted callback, at most [MAX_FORM_POST_CALLBACK_BYTES] of it, decoded as
 * Ktor decodes a form it receives, with `+` in a value read as a space, as browsers encode one.
 *
 * @throws PayloadTooLargeException when the body is longer, which is found without reading the rest.
 * @throws BadRequestException when the form holds a `%` escape that is not two hex digits. Its
 *   message names no part of the form, since the server answers with the message and logs it, and
 *   the form carries the authorization code; Ktor's decoding error, which quotes the whole form, is
 *   therefore not passed on as its cause.
 */
private suspend fun ApplicationCall.receiveCallbackForm(): Parameters {
	val body = receiveChannel().readRemaining(MAX_FORM_POST_CALLBACK_BYTES + 1).readByteArray()
	if (body.size > MAX_FORM_POST_CALLBACK_BYTES) throw PayloadTooLargeException(MAX_FORM_POST_CALLBACK_BYTES)
	return try {
		parseQueryString(body.decodeToString())
	} catch (_: URLDecodeException) {
		throw BadRequestException("The callback form is not URL-encoded correctly")
	}
}

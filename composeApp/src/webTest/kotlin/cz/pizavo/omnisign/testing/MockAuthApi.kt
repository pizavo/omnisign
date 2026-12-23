package cz.pizavo.omnisign.testing

import cz.pizavo.omnisign.web.auth.WebAuthApi
import cz.pizavo.omnisign.web.auth.WebAuthState
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandler
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json

/**
 * A [WebAuthApi] whose requests [handler] answers in place of a server, over a client that reads a non-2xx answer as
 * a value, as the bare client of [cz.pizavo.omnisign.di.webDataModule] does.
 *
 * @param state Holds the tokens of the session the API establishes.
 * @param handler Answers each request.
 */
fun mockAuthApi(state: WebAuthState = WebAuthState(), handler: MockRequestHandler): WebAuthApi = WebAuthApi(
	HttpClient(MockEngine) {
		expectSuccess = false
		install(ContentNegotiation) { json() }
		engine { addHandler(handler) }
	},
	state,
)

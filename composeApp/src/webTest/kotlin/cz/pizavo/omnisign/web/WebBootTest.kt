package cz.pizavo.omnisign.web

import arrow.core.left
import arrow.core.right
import cz.pizavo.omnisign.api.model.responses.CapabilitiesResponse
import cz.pizavo.omnisign.api.model.responses.SessionResponse
import cz.pizavo.omnisign.api.model.responses.TokenResponse
import cz.pizavo.omnisign.domain.model.error.ConfigurationError
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.repository.CapabilitiesRepository
import cz.pizavo.omnisign.testing.mockAuthApi
import cz.pizavo.omnisign.ui.platform.StorageRefusal
import cz.pizavo.omnisign.web.auth.SessionOutcome
import cz.pizavo.omnisign.web.auth.WebSessionState
import cz.pizavo.omnisign.web.auth.handoffCodeFromUrl
import cz.pizavo.omnisign.web.auth.storeVerifier
import cz.pizavo.omnisign.web.auth.takeStoredVerifier
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.browser.window
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies [WebBoot]: the app counts as signed in only once the server has said that it requires no sign-in or has
 * given a session, a server that does not answer is asked again and then reported as unreachable, and the sign-in a
 * page load carries is still completed once the server answers. A browser that refuses the app its storage ends the
 * boot at the login screen, which says so.
 *
 * The address and the tab's storage are the real ones of the page the runner serves, and are restored after each
 * test.
 */
class WebBootTest : FunSpec({

	val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
	var originalHref = ""

	beforeTest {
		originalHref = window.location.href
		window.history.replaceState(null, "", window.location.pathname)
		takeStoredVerifier()
	}

	afterTest {
		window.history.replaceState(null, "", originalHref)
		takeStoredVerifier()
	}

	/** The capabilities of a server that requires a sign-in as [authEnabled] says. */
	fun capabilities(authEnabled: Boolean): OperationResult<CapabilitiesResponse> = CapabilitiesResponse(
		allowedOperations = listOf("VALIDATE"),
		profiles = emptyList(),
		maxFileSize = 1024,
		authEnabled = authEnabled,
	).right()

	/** What the repository returns for a server that cannot be reached. */
	fun unreachable(): OperationResult<CapabilitiesResponse> = ConfigurationError.loadFromServerFailed().left()

	/** The body of a successful `/auth/exchange` or `/auth/refresh`. */
	fun tokens(): String = Json.encodeToString(
		TokenResponse(
			token = "access",
			refreshToken = "refresh",
			expiresIn = 300,
			user = SessionResponse("user-1", "signer@example.com", "Signer", "corp"),
		),
	)

	/**
	 * A server that gives [answers] in turn when it is asked for its capabilities, and the last of them from then on.
	 */
	class FakeServer(private vararg val answers: suspend () -> OperationResult<CapabilitiesResponse>) :
		CapabilitiesRepository {

		/** How many times the capabilities were asked for. */
		var asked = 0
			private set

		override suspend fun get(): OperationResult<CapabilitiesResponse> =
			answers[(asked++).coerceAtMost(answers.lastIndex)]()
	}

	test("lets the user into the app of a server that requires no sign-in, without asking it for a session") {
		val session = WebSessionState()
		val requests = mutableListOf<String>()
		val authApi = mockAuthApi { request ->
			requests += request.url.encodedPath
			respond("")
		}

		val boot = WebBoot(FakeServer({ capabilities(authEnabled = false) }), authApi, session)
		boot.state.value shouldBe WebBootState.Connecting
		session.authenticated.value shouldBe false
		boot.connect()

		boot.state.value shouldBe WebBootState.Connected(signInApi = null, SessionOutcome(authenticated = true))
		session.authenticated.value shouldBe true
		requests.shouldBeEmpty()
	}

	test("asks for a sign-in when the server requires one and holds no session") {
		val session = WebSessionState()
		val authApi = mockAuthApi { respond("", HttpStatusCode.BadRequest) }

		val boot = WebBoot(FakeServer({ capabilities(authEnabled = true) }), authApi, session)
		boot.connect()

		val connected = boot.state.value.shouldBeInstanceOf<WebBootState.Connected>()
		connected.signInApi shouldBeSameInstanceAs authApi
		connected.session shouldBe SessionOutcome(authenticated = false)
		session.authenticated.value shouldBe false
	}

	test("asks a server that does not answer again after a pause, and carries on once it does") {
		val session = WebSessionState()
		val server = FakeServer({ unreachable() }, { unreachable() }, { capabilities(authEnabled = false) })

		val boot = WebBoot(server, mockAuthApi { respond("") }, session, attempts = 3, pause = 1.milliseconds)
		boot.connect()

		server.asked shouldBe 3
		boot.state.value.shouldBeInstanceOf<WebBootState.Connected>()
		session.authenticated.value shouldBe true
	}

	test("shows neither the app nor the login screen of a server that keeps not answering, until a retry reaches it") {
		val session = WebSessionState()
		val server = FakeServer({ unreachable() }, { unreachable() }, { capabilities(authEnabled = false) })
		val boot = WebBoot(server, mockAuthApi { respond("") }, session, attempts = 2, pause = 1.milliseconds)

		boot.connect()

		server.asked shouldBe 2
		boot.state.value shouldBe WebBootState.ServerUnreachable
		session.authenticated.value shouldBe false

		boot.connect()

		server.asked shouldBe 3
		boot.state.value.shouldBeInstanceOf<WebBootState.Connected>()
		session.authenticated.value shouldBe true
	}

	test("is connecting again while a retry asks the server, which a second retry leaves alone") {
		val asked = CompletableDeferred<Unit>()
		val answer = CompletableDeferred<Unit>()
		val server = FakeServer(
			{ unreachable() },
			{
				asked.complete(Unit)
				answer.await()
				unreachable()
			},
		)
		val boot = WebBoot(server, mockAuthApi { respond("") }, WebSessionState(), attempts = 1)
		boot.connect()
		boot.state.value shouldBe WebBootState.ServerUnreachable

		coroutineScope {
			val retry = async { boot.connect() }
			asked.await()
			boot.state.value shouldBe WebBootState.Connecting
			boot.connect()
			server.asked shouldBe 2
			boot.state.value shouldBe WebBootState.Connecting
			answer.complete(Unit)
			retry.await()
		}

		boot.state.value shouldBe WebBootState.ServerUnreachable
	}

	test("counts a server that takes the request and never answers as unreachable") {
		val server = FakeServer({ awaitCancellation() })
		val boot = WebBoot(
			server,
			mockAuthApi { respond("") },
			WebSessionState(),
			attempts = 2,
			pause = 1.milliseconds,
			attemptTimeout = 5.milliseconds,
		)

		boot.connect()

		server.asked shouldBe 2
		boot.state.value shouldBe WebBootState.ServerUnreachable
	}

	test("keeps the hand-off code and its verifier while the server does not answer, and redeems them once it does") {
		val session = WebSessionState()
		val exchanged = mutableListOf<String>()
		val authApi = mockAuthApi { request ->
			exchanged += "${request.url.encodedPath} ${request.body.toByteArray().decodeToString()}"
			respond(tokens(), headers = jsonHeaders)
		}
		val server = FakeServer({ unreachable() }, { unreachable() }, { capabilities(authEnabled = true) })
		val boot = WebBoot(server, authApi, session, attempts = 2, pause = 1.milliseconds)
		window.history.replaceState(null, "", window.location.pathname + "?code=handoff-123")
		storeVerifier("verifier-1")

		boot.connect()

		boot.state.value shouldBe WebBootState.ServerUnreachable
		handoffCodeFromUrl() shouldBe "handoff-123"
		exchanged.shouldBeEmpty()

		boot.connect()

		exchanged shouldContainExactly
			listOf("""/auth/exchange {"code":"handoff-123","codeVerifier":"verifier-1"}""")
		handoffCodeFromUrl().shouldBeNull()
		val connected = boot.state.value.shouldBeInstanceOf<WebBootState.Connected>()
		connected.session shouldBe SessionOutcome(authenticated = true)
		session.authenticated.value shouldBe true
	}

	test("ends at the login screen, which says why, when the browser does not hand out the verifier of a code")
		.config(timeout = 10.seconds) {
			val session = WebSessionState()
			val authApi = mockAuthApi { respond("", HttpStatusCode.Unauthorized) }
			val boot = WebBoot(FakeServer({ capabilities(authEnabled = true) }), authApi, session)
			window.history.replaceState(null, "", window.location.pathname + "?code=handoff-123")
			storeVerifier("verifier-1") shouldBe true

			StorageRefusal.ACCESS.during { boot.connect() }

			boot.state.value.shouldBeInstanceOf<WebBootState.Connected>().session shouldBe
				SessionOutcome(authenticated = false, loginFailed = true, siteDataBlocked = true)
			session.authenticated.value shouldBe false
		}
})

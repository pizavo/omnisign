package cz.pizavo.omnisign.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*

/**
 * Verifies the attributes of the browser-facing refresh cookie.
 *
 * Every one of these is a deliberate decision documented on [setRefreshCookie], and each fails
 * quietly if it regresses: a missing `Secure` puts a refresh token on the wire in clear text, a
 * browser drops a `__Host-` cookie set on another path than `/`, and a stray `Max-Age` turns a
 * session cookie into one that survives the browser closing. None of it shows up as a failing
 * request, which is why it is pinned here rather than left to the route specs.
 * [SecureRefreshCookieTest] shows the cookie at work on a server reached over TLS.
 */
class RefreshCookieTest : FunSpec({

	val rootPath = Regex("(^|; )Path=/(;|$)")

	/**
	 * Issue a request against a route that sets the cookie, and return the rendered `Set-Cookie`, which
	 * the response has to carry.
	 *
	 * @param secure The flag under test, passed through to [setRefreshCookie].
	 * @param token The token to hand to the browser.
	 */
	suspend fun setCookieHeader(secure: Boolean, token: String = "r3fr3sh-token_AZ09"): String {
		var header = ""
		testApplication {
			application {
				routing {
					get("/set") {
						call.response.setRefreshCookie(token, secure = secure)
						call.respondText("ok")
					}
				}
			}
			header = client.get("/set").headers[HttpHeaders.SetCookie].shouldNotBeNull()
		}
		return header
	}

	/**
	 * What a route reads as the refresh token of a request whose `Cookie` header is [cookieHeader], or
	 * `null` when it finds none.
	 *
	 * @param cookieHeader The request's `Cookie` header, or `null` to send none.
	 * @param secure The flag under test, passed through to [refreshCookie].
	 */
	suspend fun tokenIn(cookieHeader: String?, secure: Boolean): String? {
		var token: String? = null
		testApplication {
			application {
				routing {
					get("/read") {
						token = call.refreshCookie(secure)
						call.respondText("ok")
					}
				}
			}
			client.get("/read") { cookieHeader?.let { header(HttpHeaders.Cookie, it) } }
		}
		return token
	}

	/** The rendered `Set-Cookie` from a route that clears the cookie, which the response has to carry. */
	suspend fun clearCookieHeader(secure: Boolean): String {
		var header = ""
		testApplication {
			application {
				routing {
					get("/clear") {
						call.response.clearRefreshCookie(secure = secure)
						call.respondText("ok")
					}
				}
			}
			header = client.get("/clear").headers[HttpHeaders.SetCookie].shouldNotBeNull()
		}
		return header
	}

	test("marks the cookie Secure when the deployment terminates TLS") {
		setCookieHeader(secure = true) shouldContain "Secure"
	}

	test("omits Secure so the cookie is not dropped over plain-http local development") {
		val header = setCookieHeader(secure = false)

		header shouldStartWith "$REFRESH_TOKEN_COOKIE="
		header shouldNotContain "Secure"
	}

	test("names a Secure cookie __Host-, so that no other host can set it") {
		refreshCookieName(secure = true) shouldBe "__Host-omnisign_refresh"
		refreshCookieName(secure = false) shouldBe "omnisign_refresh"
		setCookieHeader(secure = true) shouldStartWith "__Host-omnisign_refresh="
	}

	test("keeps the cookie out of reach of script") {
		setCookieHeader(secure = true) shouldContain "HttpOnly"
	}

	test("withholds the cookie from genuinely cross-site requests") {
		setCookieHeader(secure = true) shouldContain "SameSite=Lax"
	}

	test("sets the cookie on the root path, which the __Host- prefix requires, and over plain http too") {
		setCookieHeader(secure = true) shouldContain rootPath
		setCookieHeader(secure = false) shouldContain rootPath
	}

	test("issues a session cookie that dies with the browser") {
		val header = setCookieHeader(secure = true)

		header shouldNotContain "Max-Age"
		header shouldNotContain "Expires"
	}

	test("keeps the cookie host-only so a sibling subdomain cannot read it") {
		setCookieHeader(secure = true) shouldNotContain "Domain"
	}

	test("renders no encoding marker onto a browser-facing cookie") {
		setCookieHeader(secure = true) shouldNotContain "x-enc"
	}

	test("carries a base64url token through unchanged") {
		val token = "abcXYZ089-_token"

		setCookieHeader(secure = true, token = token) shouldStartWith "__Host-omnisign_refresh=$token;"
	}

	test("clears with the same name, path and Secure so the browser replaces the original") {
		val cleared = clearCookieHeader(secure = true)

		cleared shouldStartWith "__Host-omnisign_refresh=;"
		cleared shouldContain rootPath
		cleared shouldContain "Secure"
		cleared shouldContain "HttpOnly"
		cleared shouldContain "SameSite=Lax"
	}

	test("expires the cookie when clearing it") {
		clearCookieHeader(secure = true) shouldContain "Max-Age=0"
	}

	test("clearing an insecure cookie stays insecure so it still matches") {
		val cleared = clearCookieHeader(secure = false)

		cleared shouldStartWith "$REFRESH_TOKEN_COOKIE=;"
		cleared shouldContain rootPath
		cleared shouldContain "Max-Age=0"
		cleared shouldNotContain "Secure"
	}

	test("reads the token back from the request") {
		tokenIn("$REFRESH_TOKEN_COOKIE=abcXYZ089-_token", secure = false) shouldBe "abcXYZ089-_token"
		tokenIn("__Host-omnisign_refresh=abcXYZ089-_token", secure = true) shouldBe "abcXYZ089-_token"
	}

	test("a Secure cookie counts only under its __Host- name, wherever a cookie of the plain name stands") {
		tokenIn("omnisign_refresh=planted", secure = true).shouldBeNull()
		tokenIn("__Host-omnisign_refresh=own; omnisign_refresh=planted", secure = true) shouldBe "own"
		tokenIn("omnisign_refresh=planted; __Host-omnisign_refresh=own", secure = true) shouldBe "own"
	}

	test("over plain http, the last of several cookies counts, which is the one with the shortest path") {
		tokenIn("omnisign_refresh=of-2.1.0; omnisign_refresh=own", secure = false) shouldBe "own"
	}

	test("refuses a cookie with a malformed % as a mistake of the request, without repeating it") {
		testApplication {
			lateinit var refusal: BadRequestException
			application {
				routing {
					get("/read") {
						refusal = shouldThrow<BadRequestException> { call.refreshCookie(secure = false) }
						call.respondText("refused")
					}
				}
			}

			client.get("/read") { header(HttpHeaders.Cookie, "$REFRESH_TOKEN_COOKIE=token%zz") }.bodyAsText() shouldBe
				"refused"

			refusal.message shouldBe "A cookie of the request is not URL-encoded correctly"
			refusal.cause.shouldBeNull()
		}
	}

	test("reports no token when the cookie is absent") {
		tokenIn(null, secure = false).shouldBeNull()
		tokenIn(null, secure = true).shouldBeNull()
	}

	test("treats a cleared-but-not-yet-dropped cookie as no token") {
		tokenIn("$REFRESH_TOKEN_COOKIE=", secure = false).shouldBeNull()
	}
})

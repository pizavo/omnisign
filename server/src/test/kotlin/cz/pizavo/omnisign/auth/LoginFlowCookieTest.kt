package cz.pizavo.omnisign.auth

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*
import java.security.MessageDigest
import java.util.Base64

/**
 * Verifies the cookie that ties a login to the browser that started it: its name, its path, the
 * attributes it is set and cleared with, and how a request is checked for it.
 *
 * `AuthRoutesTest` shows the cookie at work in whole logins. The attributes are pinned here, since
 * each fails quietly if it regresses: `SameSite=Strict` or a wrong `Path` keeps the browser from
 * sending the cookie back with the identity provider's redirect, refusing every login, while a
 * missing `HttpOnly`, `Secure` or `Max-Age` fails no request at all.
 */
class LoginFlowCookieTest : FunSpec({

	val state = "loginstatenonce+000000000000002a+0123456789abcdef"
	val path = "/auth/callback/github"

	/**
	 * Issue a request against a route that sets the cookie for [state], and return the rendered
	 * `Set-Cookie`.
	 *
	 * @param secure The flag under test, passed through to [setLoginFlowCookie].
	 */
	suspend fun setCookieHeader(secure: Boolean): String {
		var header = ""
		testApplication {
			application {
				routing {
					get("/set") {
						call.response.setLoginFlowCookie(state, path, secure)
						call.respondText("ok")
					}
				}
			}
			header = client.get("/set").headers[HttpHeaders.SetCookie].orEmpty()
		}
		return header
	}

	/**
	 * The rendered `Set-Cookie` from a route that clears the cookie for [state].
	 *
	 * @param secure The flag under test, passed through to [clearLoginFlowCookie].
	 */
	suspend fun clearCookieHeader(secure: Boolean): String {
		var header = ""
		testApplication {
			application {
				routing {
					get("/clear") {
						call.response.clearLoginFlowCookie(state, path, secure)
						call.respondText("ok")
					}
				}
			}
			header = client.get("/clear").headers[HttpHeaders.SetCookie].orEmpty()
		}
		return header
	}

	/**
	 * Whether a route finds the cookie for [state] on a request whose `Cookie` header is
	 * [cookieHeader].
	 *
	 * @param cookieHeader The request's `Cookie` header, or `null` to send none.
	 */
	suspend fun foundWith(cookieHeader: String?): Boolean {
		var found = false
		testApplication {
			application {
				routing {
					get("/check") {
						found = call.request.hasLoginFlowCookie(state)
						call.respondText("ok")
					}
				}
			}
			client.get("/check") { cookieHeader?.let { header(HttpHeaders.Cookie, it) } }
		}
		return found
	}

	test("the cookie is named after the SHA-256 digest of the state in unpadded base64url") {
		val digest = MessageDigest.getInstance("SHA-256").digest(state.toByteArray(Charsets.UTF_8))
		val expected = "omnisign_login_" + Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
		loginFlowCookieName(state) shouldBe expected
	}

	test("two states give cookies of different names") {
		loginFlowCookieName(state) shouldNotBe loginFlowCookieName(state + "x")
	}

	test("the cookie path is the callback URL's path, with the prefix of a server reached under one") {
		loginFlowCookiePath("http://127.0.0.1:8080/auth/callback/github") shouldBe "/auth/callback/github"
		loginFlowCookiePath("https://sign.example.org/omnisign/auth/callback/eduid") shouldBe
			"/omnisign/auth/callback/eduid"
	}

	test("the cookie is set under its name with a value, on the callback path, for the login flow's lifetime") {
		val header = setCookieHeader(secure = true)
		header shouldStartWith "${loginFlowCookieName(state)}=1;"
		header shouldContain "Path=$path"
		header shouldContain "Max-Age=${LOGIN_FLOW_TTL.inWholeSeconds}"
	}

	test("the cookie is HttpOnly and SameSite=Lax, host-only, and carries no encoding marker") {
		val header = setCookieHeader(secure = true)
		header shouldContain "HttpOnly"
		header shouldContain "SameSite=Lax"
		header shouldNotContain "Domain"
		header shouldNotContain "x-enc"
	}

	test("the cookie is Secure exactly when asked to be") {
		setCookieHeader(secure = true) shouldContain "Secure"
		setCookieHeader(secure = false) shouldNotContain "Secure"
	}

	test("clearing writes the name with no value and Max-Age=0 on the same path, Secure when asked") {
		val cleared = clearCookieHeader(secure = true)
		cleared shouldStartWith "${loginFlowCookieName(state)}=;"
		cleared shouldContain "Max-Age=0"
		cleared shouldContain "Path=$path"
		cleared shouldContain "HttpOnly"
		cleared shouldContain "SameSite=Lax"
		cleared shouldContain "Secure"
		clearCookieHeader(secure = false) shouldNotContain "Secure"
	}

	test("a request carries the cookie only when one of its name has a value") {
		foundWith("${loginFlowCookieName(state)}=1") shouldBe true
		foundWith("other=1; ${loginFlowCookieName(state)}=1") shouldBe true
		foundWith(null) shouldBe false
		foundWith("${loginFlowCookieName(state + "x")}=1") shouldBe false
		foundWith("${loginFlowCookieName(state)}=") shouldBe false
	}
})

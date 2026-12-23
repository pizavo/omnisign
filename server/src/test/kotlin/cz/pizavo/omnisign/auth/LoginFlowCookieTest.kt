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
import kotlin.io.encoding.Base64

/**
 * Verifies the cookie that ties a login to the browser that started it: its name, with the
 * `__Host-` prefix when it is `Secure`, the attributes it is set and cleared with, and how a request
 * is checked for it.
 *
 * `AuthRoutesTest` shows the cookie at work in whole logins. The attributes are pinned here, since
 * each fails quietly if it regresses: `SameSite=Strict` keeps the browser from sending the cookie
 * back with the identity provider's redirect, refusing every login, and a browser drops a `__Host-`
 * cookie set on another path than `/`, while a missing `HttpOnly`, `Secure` or `Max-Age` fails no
 * request at all.
 */
class LoginFlowCookieTest : FunSpec({

	val state = "loginstatenonce+000000000000002a+0123456789abcdef"
	val rootPath = Regex("(^|; )Path=/(;|$)")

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
						call.response.setLoginFlowCookie(state, secure)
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
						call.response.clearLoginFlowCookie(state, secure)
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
	 * @param secure The flag under test, passed through to [hasLoginFlowCookie].
	 */
	suspend fun foundWith(cookieHeader: String?, secure: Boolean = false): Boolean {
		var found = false
		testApplication {
			application {
				routing {
					get("/check") {
						found = call.request.hasLoginFlowCookie(state, secure)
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
		val expected = "omnisign_login_" + Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(digest)
		loginFlowCookieName(state, secure = false) shouldBe expected
	}

	test("a Secure cookie's name starts with __Host-, so that no other host can set it") {
		loginFlowCookieName(state, secure = true) shouldBe "__Host-" + loginFlowCookieName(state, secure = false)
	}

	test("two states give cookies of different names") {
		loginFlowCookieName(state, secure = false) shouldNotBe loginFlowCookieName(state + "x", secure = false)
		loginFlowCookieName(state, secure = true) shouldNotBe loginFlowCookieName(state + "x", secure = true)
	}

	test("the cookie is set under its name with a value, on the root path, for the login flow's lifetime") {
		listOf(true, false).forEach { secure ->
			val header = setCookieHeader(secure)
			header shouldStartWith "${loginFlowCookieName(state, secure)}=1;"
			header shouldContain rootPath
			header shouldContain "Max-Age=${LOGIN_FLOW_TTL.inWholeSeconds}"
		}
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

	test("clearing writes the name with no value and Max-Age=0 on the root path, Secure when asked") {
		val cleared = clearCookieHeader(secure = true)
		cleared shouldStartWith "${loginFlowCookieName(state, secure = true)}=;"
		cleared shouldContain "Max-Age=0"
		cleared shouldContain rootPath
		cleared shouldContain "HttpOnly"
		cleared shouldContain "SameSite=Lax"
		cleared shouldContain "Secure"
		val clearedPlain = clearCookieHeader(secure = false)
		clearedPlain shouldStartWith "${loginFlowCookieName(state, secure = false)}=;"
		clearedPlain shouldNotContain "Secure"
	}

	test("a request carries the cookie only when one of its name has a value") {
		foundWith("${loginFlowCookieName(state, secure = false)}=1") shouldBe true
		foundWith("other=1; ${loginFlowCookieName(state, secure = false)}=1") shouldBe true
		foundWith(null) shouldBe false
		foundWith("${loginFlowCookieName(state + "x", secure = false)}=1") shouldBe false
		foundWith("${loginFlowCookieName(state, secure = false)}=") shouldBe false
	}

	test("a Secure cookie counts only under its __Host- name") {
		foundWith("${loginFlowCookieName(state, secure = true)}=1", secure = true) shouldBe true
		foundWith("${loginFlowCookieName(state, secure = false)}=1", secure = true) shouldBe false
		foundWith("${loginFlowCookieName(state, secure = true)}=1", secure = false) shouldBe false
	}
})

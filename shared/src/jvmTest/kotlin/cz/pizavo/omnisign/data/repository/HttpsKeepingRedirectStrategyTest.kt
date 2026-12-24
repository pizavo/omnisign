package cz.pizavo.omnisign.data.repository

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.apache.hc.client5.http.classic.methods.HttpGet
import org.apache.hc.client5.http.protocol.HttpClientContext
import org.apache.hc.core5.http.HttpHeaders
import org.apache.hc.core5.http.message.BasicHttpRequest
import org.apache.hc.core5.http.message.BasicHttpResponse
import java.net.URI

/**
 * Verifies which redirects an [HttpsKeepingRedirectStrategy] follows, and what it says about one it does
 * not.
 */
class HttpsKeepingRedirectStrategyTest : FunSpec({

	/**
	 * Where the strategy sends a request for [url] whose answer redirects it to [location], after HttpClient has
	 * followed redirects to the addresses in [followed] for it.
	 */
	fun follow(url: String, location: String, followed: List<String> = emptyList()): URI =
		HttpsKeepingRedirectStrategy().getLocationURI(
			HttpGet(url),
			BasicHttpResponse(307).apply { setHeader(HttpHeaders.LOCATION, location) },
			HttpClientContext.create().apply { followed.forEach { redirectLocations.add(URI(it)) } },
		)

	/** What the error says when the strategy does not follow that redirect. */
	fun refusal(url: String, location: String): String? =
		shouldThrow<InsecureRedirectException> { follow(url, location) }.message

	test("a redirect from https to another scheme is not followed, however the schemes are written") {
		listOf("https://tsa.test/tsr", "HTTPS://tsa.test/tsr").forEach { url ->
			listOf(
				"http://tsa.test:443/tsr" to "http://tsa.test:443",
				"HTTP://other.test/" to "http://other.test",
				"ftp://tsa.test/tsr" to "ftp://tsa.test",
				"mailto:tsa" to "mailto",
			).forEach { (location, shown) ->
				withClue("$url to $location") {
					refusal(url, location) shouldBe "The server tsa.test redirected the https request to $shown, " +
							"where it would travel unencrypted, so it was not sent there"
				}
			}
		}
	}

	test("the error leaves out what may be secret in either address") {
		refusal("https://user:secret@tsa.test/tsr?key=secret", "http://user:secret@tsa.test/moved?key=secret") shouldBe
				"The server tsa.test redirected the https request to http://tsa.test, " +
				"where it would travel unencrypted, so it was not sent there"
	}

	test("a redirect to an address that is not valid is not followed, and the error shows nothing of the address") {
		listOf("https://tsa.test/tsr", "http://tsa.test/tsr").forEach { url ->
			listOf(
				"https://tsa.test/moved ?key=secret",
				"https://tsa.test:port/moved?key=secret",
				"https://tsa.test:99999/moved?key=secret",
				"//:99999/moved?key=secret",
				"//@%20?key=secret",
				"https:///moved?key=secret",
				"https:moved?key=secret",
				"moved ?key=secret",
			).forEach { location ->
				withClue("$url to $location") {
					val failure = shouldThrow<UnusableRedirectException> { follow(url, location) }

					failure.message shouldBe "The server tsa.test redirected the request to an address that is not valid"
					failure.cause shouldBe null
				}
			}
		}
	}

	test("a redirect to where the request has been redirected before is not followed, and its address not shown") {
		val moved = "https://tsa.test/moved?key=secret"
		listOf(moved, "https://TSA.test/moved?key=secret", "/moved?key=secret", "/x/../moved?key=secret").forEach {
			withClue(it) {
				shouldThrow<UnusableRedirectException> {
					follow("https://tsa.test/again", it, followed = listOf("https://tsa.test/first", moved))
				}.message shouldBe "The server tsa.test redirected the request in a circle"
			}
		}

		follow("https://tsa.test/again", "https://tsa.test/moved?key=other", listOf(moved)) shouldBe
				URI("https://tsa.test/moved?key=other")
	}

	test("a request without an authority is refused all the same") {
		val request = BasicHttpRequest("GET", null, null, "/tsr").apply { scheme = "https" }
		val response = BasicHttpResponse(307).apply { setHeader(HttpHeaders.LOCATION, "http://tsa.test/tsr") }

		shouldThrow<InsecureRedirectException> {
			HttpsKeepingRedirectStrategy().getLocationURI(request, response, HttpClientContext.create())
		}
	}

	test("every other redirect is followed") {
		mapOf(
			("https://tsa.test/tsr" to "https://other.test/tsr") to "https://other.test/tsr",
			("https://tsa.test/tsr" to "HTTPS://tsa.test/moved") to "HTTPS://tsa.test/moved",
			("https://tsa.test/tsr" to "/moved") to "https://tsa.test/moved",
			("https://tsa.test/tsr" to "//other.test/moved") to "https://other.test/moved",
			("http://tsa.test/tsr" to "https://tsa.test/tsr") to "https://tsa.test/tsr",
			("http://tsa.test/tsr" to "http://other.test/tsr") to "http://other.test/tsr",
		).forEach { (redirect, target) ->
			withClue(redirect) { follow(redirect.first, redirect.second) shouldBe URI(target) }
		}
	}
})

package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.config.HstsConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*

/**
 * Verifies the [configureDefaultHeaders] plugin adds expected response headers, among them a `Server`
 * header that names no version, and that a server terminating TLS itself sends
 * `Strict-Transport-Security` only on responses over TLS, and once on each, also on one StatusPages
 * writes after a response failed.
 */
class DefaultHeadersTest : FunSpec({

	/** Install the default headers, with [hstsConfig], in front of a route `/test`. */
	fun ApplicationTestBuilder.configureTestApp(hstsConfig: HstsConfig? = null) {
		application {
			configureDefaultHeaders(hstsConfig = hstsConfig)
			routing { get("/test") { call.respondText("ok") } }
		}
	}

	test("X-Powered-By header is not present in responses") {
		testApplication {
			configureTestApp()
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.OK
			response.headers["X-Powered-By"].shouldBeNull()
		}
	}

	test("the Server header names the product, once, with no framework and no version") {
		testApplication {
			configureTestApp()
			client.get("/test").headers.getAll(HttpHeaders.Server) shouldBe listOf("OmniSign")
			client.get("/missing").headers.getAll(HttpHeaders.Server) shouldBe listOf("OmniSign")
		}
	}

	test("X-Content-Type-Options nosniff header is present") {
		testApplication {
			configureTestApp()
			val response = client.get("/test")
			response.headers["X-Content-Type-Options"] shouldBe "nosniff"
		}
	}

	test("X-Frame-Options DENY header is present") {
		testApplication {
			configureTestApp()
			val response = client.get("/test")
			response.headers["X-Frame-Options"] shouldBe "DENY"
		}
	}

	test("Referrer-Policy header is present") {
		testApplication {
			configureTestApp()
			val response = client.get("/test")
			response.headers["Referrer-Policy"] shouldBe "strict-origin-when-cross-origin"
		}
	}

	test("Content-Security-Policy header restricts all sources") {
		testApplication {
			configureTestApp()
			val response = client.get("/test")
			response.headers["Content-Security-Policy"] shouldBe "default-src 'none'; frame-ancestors 'none'"
		}
	}

	test("Strict-Transport-Security is absent when hstsConfig is null") {
		testApplication {
			configureTestApp(hstsConfig = null)
			val response = client.get("/test")
			response.headers["Strict-Transport-Security"].shouldBeNull()
		}
	}

	test("Strict-Transport-Security uses maxAgeSeconds and includeSubDomains by default") {
		testApplication {
			configureTestApp(hstsConfig = HstsConfig())
			val response = client.get("/test")
			response.headers["Strict-Transport-Security"] shouldBe "max-age=31536000; includeSubDomains"
		}
	}

	test("Strict-Transport-Security omits includeSubDomains when disabled") {
		testApplication {
			configureTestApp(hstsConfig = HstsConfig(includeSubDomains = false))
			val response = client.get("/test")
			response.headers["Strict-Transport-Security"] shouldBe "max-age=31536000"
		}
	}

	test("Strict-Transport-Security appends preload directive when enabled") {
		testApplication {
			configureTestApp(hstsConfig = HstsConfig(preload = true))
			val response = client.get("/test")
			response.headers["Strict-Transport-Security"] shouldBe "max-age=31536000; includeSubDomains; preload"
		}
	}

	test("Strict-Transport-Security respects custom maxAgeSeconds") {
		testApplication {
			configureTestApp(hstsConfig = HstsConfig(maxAgeSeconds = 300))
			val response = client.get("/test")
			response.headers["Strict-Transport-Security"] shouldBe "max-age=300; includeSubDomains"
		}
	}

	test("when the server terminates TLS, Strict-Transport-Security goes only on responses sent over TLS") {
		testApplication {
			application {
				configureDefaultHeaders(hstsConfig = HstsConfig(), terminatesTls = true)
				routing { get("/test") { call.respondText("ok") } }
			}

			val secure = client.get("https://localhost/test")
			secure.headers["Strict-Transport-Security"] shouldBe "max-age=31536000; includeSubDomains"
			val plain = client.get("http://localhost/test")
			plain.headers["Strict-Transport-Security"].shouldBeNull()
			plain.headers["X-Content-Type-Options"] shouldBe "nosniff"
		}
	}

	/**
	 * A response body no serializer handles, so that responding with it fails and StatusPages
	 * answers in its place.
	 */
	class Unserializable

	test("Strict-Transport-Security goes out once when a response fails and StatusPages answers instead") {
		testApplication {
			application {
				configureDefaultHeaders(hstsConfig = HstsConfig(), terminatesTls = true)
				configureSerialization()
				configureStatusPages()
				routing { get("/unserializable") { call.respond(Unserializable()) } }
			}

			val response = client.get("https://localhost/unserializable")
			response.status shouldNotBe HttpStatusCode.OK
			response.headers.getAll("Strict-Transport-Security") shouldBe listOf("max-age=31536000; includeSubDomains")
			response.headers.getAll("X-Content-Type-Options") shouldBe listOf("nosniff")
			response.headers.getAll(HttpHeaders.Server) shouldBe listOf("OmniSign")
		}
	}
})

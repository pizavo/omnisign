package cz.pizavo.omnisign.plugins

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldBeEmpty
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*

/**
 * Verifies the [configureAutoHeadResponse] plugin auto-responds to HEAD requests, with the headers of the
 * GET response and without its body.
 */
class AutoHeadResponseTest : FunSpec({

	test("HEAD request to a GET route returns 200 with no body") {
		testApplication {
			application {
				configureAutoHeadResponse()
				routing {
					get("/test") {
						call.respondText("payload")
					}
				}
			}
			val get = client.get("/test")
			val response = client.head("/test")

			response.status shouldBe HttpStatusCode.OK
			response.bodyAsText().shouldBeEmpty()
			listOf(HttpHeaders.ContentType, HttpHeaders.ContentLength).forEach { name ->
				response.headers[name] shouldBe get.headers[name].shouldNotBeNull()
			}
		}
	}
})


package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.config.RateLimitConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.plugins.ratelimit.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*

/**
 * Verifies whom each zone of [configureRateLimiting] counts a request against: all addresses of one IPv6 /64 network
 * share a quota, another network, an IPv4 address and the other zone have their own, and texts in place of an address
 * share one.
 *
 * Ktor's test engine reports every peer as `localhost`, so each request names in a header the address the server is
 * to take for its sender's.
 */
class RateLimitTest : FunSpec({

	val ok = HttpStatusCode.OK
	val tooManyRequests = HttpStatusCode.TooManyRequests
	val senderHeader = "X-Test-Sender"

	/** Run a server whose zones each allow a client two requests, at `/auth` and `/api`, and hand it to [block]. */
	fun withZones(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
		application {
			intercept(ApplicationCallPipeline.Setup) {
				call.request.headers[senderHeader]?.let { call.mutableOriginConnectionPoint.remoteAddress = it }
			}
			val zone = RateLimitConfig.Zone(limit = 2, refillPeriodSeconds = 3600)
			configureRateLimiting(RateLimitConfig(auth = zone, api = zone))
			routing {
				rateLimit(AUTH_RATE_LIMIT_NAME) { get("/auth") { call.respondText("within the quota") } }
				rateLimit(API_RATE_LIMIT_NAME) { get("/api") { call.respondText("within the quota") } }
			}
		}
		block()
	}

	/** The statuses of the answers to one request to [path] from each of [senders], in turn. */
	suspend fun ApplicationTestBuilder.statuses(path: String, vararg senders: String): List<HttpStatusCode> =
		senders.map { sender -> client.get(path) { header(senderHeader, sender) }.status }

	for (path in listOf("/auth", "/api")) {
		test("in the zone of $path, a new address of the same IPv6 network brings no new quota") {
			withZones {
				statuses(path, "2001:db8:0:1::1", "2001:db8:0:1::2", "2001:db8:0:1:ffff::3") shouldBe
					listOf(ok, ok, tooManyRequests)
				statuses(path, "2001:db8:0:2::1", "192.0.2.1", "192.0.2.2") shouldBe listOf(ok, ok, ok)
			}
		}
	}

	test("a client that has spent one zone's quota still has the other's") {
		withZones {
			statuses("/auth", "2001:db8::1", "2001:db8::2", "2001:db8::3") shouldBe listOf(ok, ok, tooManyRequests)
			statuses("/api", "2001:db8::4") shouldBe listOf(ok)
		}
	}

	test("requests whose sender's address is unknown share one quota") {
		withZones {
			statuses("/api", "unknown", "one.example", "two.example") shouldBe listOf(ok, ok, tooManyRequests)
		}
	}
})

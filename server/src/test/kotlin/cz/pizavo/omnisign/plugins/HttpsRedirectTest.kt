package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.routes.HEALTH_PATH
import cz.pizavo.omnisign.config.ProxyConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.TlsConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.testing.*

/**
 * Verifies the [configureHttpsRedirect] plugin behaviour under different configurations: with direct
 * TLS a plain HTTP request is redirected permanently to the same URL on the TLS port, unless it is a
 * `GET` or `HEAD` for the health check's own path, and nothing is redirected without TLS or behind a
 * reverse proxy.
 */
class HttpsRedirectTest : FunSpec({

	test("redirect is not installed when TLS is null") {
		testApplication {
			application {
				configureHttpsRedirect(ServerConfig(tls = null, proxy = null))
				routing {
					get("/test") {
						call.respondText("ok")
					}
				}
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.OK
		}
	}

	test("redirect is not installed when reverse-proxy mode is enabled") {
		val tls = TlsConfig(keystorePath = "/tmp/ks.p12")
		val proxy = ProxyConfig(enabled = true, trusted = listOf("127.0.0.1"))
		testApplication {
			application {
				configureHttpsRedirect(ServerConfig(tls = tls, proxy = proxy))
				routing {
					get("/test") {
						call.respondText("ok")
					}
				}
			}
			val response = client.get("/test")
			response.status shouldBe HttpStatusCode.OK
		}
	}

	test("with direct TLS, plain HTTP is redirected permanently to the same URL on the TLS port") {
		testApplication {
			application {
				configureHttpsRedirect(ServerConfig(tls = TlsConfig(keystorePath = "/tmp/ks.p12", port = 8443)))
				routing { get("/test") { call.respondText("ok") } }
			}
			val client = createClient { followRedirects = false }

			val redirect = client.get("http://localhost/test?a=b")
			redirect.status shouldBe HttpStatusCode.MovedPermanently
			redirect.headers[HttpHeaders.Location] shouldBe "https://localhost:8443/test?a=b"
			client.get("https://localhost/test").status shouldBe HttpStatusCode.OK
		}
	}

	test("with direct TLS, only GET and HEAD for the health check's own path are answered over plain HTTP") {
		testApplication {
			application {
				configureAutoHeadResponse()
				configureHttpsRedirect(ServerConfig(tls = TlsConfig(keystorePath = "/tmp/ks.p12")))
				routing {
					get(HEALTH_PATH) { call.respondText("healthy") }
					post(HEALTH_PATH) { call.respondText("posted") }
				}
			}
			val client = createClient { followRedirects = false }

			client.get("http://localhost$HEALTH_PATH").status shouldBe HttpStatusCode.OK
			client.get("http://localhost$HEALTH_PATH?probe=1").status shouldBe HttpStatusCode.OK
			client.head("http://localhost$HEALTH_PATH").status shouldBe HttpStatusCode.OK
			client.post("http://localhost$HEALTH_PATH").status shouldBe HttpStatusCode.MovedPermanently
			client.options("http://localhost$HEALTH_PATH").status shouldBe HttpStatusCode.MovedPermanently
			client.get("http://localhost$HEALTH_PATH/").status shouldBe HttpStatusCode.MovedPermanently
			client.get("http://localhost/api/v1/healthz").status shouldBe HttpStatusCode.MovedPermanently
		}
	}
})


package cz.pizavo.omnisign.api.routes

import cz.pizavo.omnisign.api.model.responses.ApiError
import cz.pizavo.omnisign.api.model.responses.GlobalConfigResponse
import cz.pizavo.omnisign.api.model.responses.ProfileConfigResponse
import cz.pizavo.omnisign.api.model.responses.ResolvedConfigResponse
import cz.pizavo.omnisign.api.model.responses.TrustedCertificateResponse
import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ReadOnlyConfigRepository
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.config.SigningConfigLoader
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.repository.ConfigRepository
import cz.pizavo.omnisign.module
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlinx.serialization.json.Json
import org.koin.dsl.module
import org.koin.ktor.ext.getKoin
import java.security.KeyStore
import java.security.cert.X509Certificate
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/**
 * Integration tests for the config read-only routes added by [configRoutes].
 */
class ConfigRoutesTest : FunSpec({

	val json = Json { ignoreUnknownKeys = true }

	val chain = KeyStore.getInstance("PKCS12").run {
		ConfigRoutesTest::class.java.getResourceAsStream("/e2e/signer.test.p12")!!
			.use { load(it, "test1234".toCharArray()) }
		getCertificateChain("key").map { it as X509Certificate }
	}
	val policyDir = tempdir().toPath()
	policyDir.resolve("signer.der").writeBytes(chain.first().encoded)
	policyDir.resolve("ca.der").writeBytes(chain.last().encoded)

	val signingFile = policyDir.resolve("signing.yml")
	signingFile.writeText(
		"""
		global:
		  defaultHashAlgorithm: SHA384
		  validation:
		    trustedCertificates:
		      - path: signer.der
		        type: TSA
		profiles:
		  inline:
		    - name: qualified
		      hashAlgorithm: SHA512
		      validation:
		        trustedCertificates:
		          - path: ca.der
		            type: CA
		    - name: archival
		""".trimIndent(),
	)

	/**
	 * The configuration of a server whose policy has the profiles `qualified` and `archival`, in that
	 * order, and trusts another certificate in its global scope than in `qualified`.
	 */
	val policyServer = ServerConfig(
		listen = ListenConfig(host = "127.0.0.1"),
		operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
		cors = CorsConfig(allowedOrigins = listOf("*")),
		signingConfigFile = signingFile.toString(),
		trustStoreDir = tempdir().path,
	)

	test("GET /api/v1/config/global returns 200 with a valid global config response") {
		testApplication {
			application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
			val response = client.get("/api/v1/config/global")
			response.status shouldBe HttpStatusCode.OK
			val body = json.decodeFromString<GlobalConfigResponse>(response.bodyAsText())
			HashAlgorithm.entries.contains(body.defaultHashAlgorithm) shouldBe true
			SignatureLevel.entries.contains(body.defaultSignatureLevel) shouldBe true
		}
	}

	test("GET /api/v1/config/profiles returns 200 with a valid profile list") {
		testApplication {
			application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
			val response = client.get("/api/v1/config/profiles")
			response.status shouldBe HttpStatusCode.OK
			json.decodeFromString<List<ProfileConfigResponse>>(response.bodyAsText())
		}
	}

	test("GET /api/v1/config/profiles/{name} returns 404 for unknown profile") {
		testApplication {
			application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
			val response = client.get("/api/v1/config/profiles/nonexistent")
			response.status shouldBe HttpStatusCode.NotFound
			val body = json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "PROFILE_NOT_FOUND"
		}
	}

	test("GET /api/v1/config/resolved without profile param returns a valid resolved config") {
		testApplication {
			application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
			val response = client.get("/api/v1/config/resolved")
			response.status shouldBe HttpStatusCode.OK
			val body = json.decodeFromString<ResolvedConfigResponse>(response.bodyAsText())
			body.resolvedProfileName.shouldBeNull()
			HashAlgorithm.entries.contains(body.hashAlgorithm) shouldBe true
			SignatureLevel.entries.contains(body.signatureLevel) shouldBe true
		}
	}

	test("GET /api/v1/config/resolved with a profile returns its own settings, and the global ones for the rest") {
		testApplication {
			application { module(policyServer) }
			mapOf("qualified" to HashAlgorithm.SHA512, "archival" to HashAlgorithm.SHA384).forEach { (profile, hash) ->
				val response = client.get("/api/v1/config/resolved?profile=$profile")
				response.status shouldBe HttpStatusCode.OK
				val body = json.decodeFromString<ResolvedConfigResponse>(response.bodyAsText())
				body.resolvedProfileName shouldBe profile
				body.hashAlgorithm shouldBe hash
			}
		}
	}

	test("GET /api/v1/config/resolved with unknown profile returns 404") {
		testApplication {
			application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
			val response = client.get("/api/v1/config/resolved?profile=ghost")
			response.status shouldBe HttpStatusCode.NotFound
			val body = json.decodeFromString<ApiError>(response.bodyAsText())
			body.error shouldBe "PROFILE_NOT_FOUND"
		}
	}

	test("GET /api/v1/config/resolved does not fall back to stored activeProfile") {
		val stored = SigningConfigLoader().load(signingFile.toString()).copy(activeProfile = "qualified")
		testApplication {
			application {
				module(policyServer)
				getKoin().loadModules(listOf(module { single<ConfigRepository> { ReadOnlyConfigRepository(stored) } }))
			}
			val resolvedResponse = client.get("/api/v1/config/resolved")
			resolvedResponse.status shouldBe HttpStatusCode.OK
			val body = json.decodeFromString<ResolvedConfigResponse>(resolvedResponse.bodyAsText())
			body.resolvedProfileName.shouldBeNull()
			body.hashAlgorithm shouldBe HashAlgorithm.SHA384
		}
	}

	test("GET /api/v1/config/profiles returns sorted list") {
		testApplication {
			application { module(policyServer) }
			val response = client.get("/api/v1/config/profiles")
			response.status shouldBe HttpStatusCode.OK
			val body = json.decodeFromString<List<ProfileConfigResponse>>(response.bodyAsText())
			body.map { it.name } shouldBe listOf("archival", "qualified")
		}
	}

	test("GET /api/v1/config/trusted-certificates returns 200 with the global-scope certificate list") {
		testApplication {
			application { module(policyServer) }
			val response = client.get("/api/v1/config/trusted-certificates")
			response.status shouldBe HttpStatusCode.OK
			val body = json.decodeFromString<List<TrustedCertificateResponse>>(response.bodyAsText())
			body.map { it.subjectDN to it.type } shouldBe
				listOf(chain.first().subjectX500Principal.name to TrustedCertificateType.TSA)
		}
	}

	test("GET /api/v1/config/trusted-certificates with a profile returns 200 with that scope's certificate list") {
		testApplication {
			application { module(policyServer) }
			val response = client.get("/api/v1/config/trusted-certificates?profile=qualified")
			response.status shouldBe HttpStatusCode.OK
			val body = json.decodeFromString<List<TrustedCertificateResponse>>(response.bodyAsText())
			body.map { it.subjectDN to it.type } shouldBe
				listOf(chain.last().subjectX500Principal.name to TrustedCertificateType.CA)
		}
	}

	test("GET /api/v1/config/trusted-certificates with unknown profile returns 404") {
		testApplication {
			application { module(policyServer) }
			val response = client.get("/api/v1/config/trusted-certificates?profile=qualifed")
			response.status shouldBe HttpStatusCode.NotFound
			json.decodeFromString<ApiError>(response.bodyAsText()) shouldBe
				ApiError(error = "PROFILE_NOT_FOUND", message = "Profile 'qualifed' does not exist")
		}
	}

	test("GET /api/v1/config/export returns a ZIP configuration archive as an attachment") {
		testApplication {
			application { module(ServerConfig(listen = ListenConfig(host = "127.0.0.1"), operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)), cors = CorsConfig(allowedOrigins = listOf("*")))) }
			val response = client.get("/api/v1/config/export")
			response.status shouldBe HttpStatusCode.OK
			response.contentType()?.withoutParameters() shouldBe ContentType.Application.Zip
			(response.headers[HttpHeaders.ContentDisposition]?.contains("omnisign-config.zip") == true) shouldBe true
			val zipFileHeader = "PK\u0003\u0004".encodeToByteArray().toList()
			response.readRawBytes().take(zipFileHeader.size) shouldBe zipFileHeader
		}
	}

	test("the settings name the server's files without the directories that hold them") {
		val signingFile = tempdir().toPath().resolve("signing.yml")
		signingFile.writeText(
			"""
			global:
			  validation:
			    policyType: CUSTOM_FILE
			    customPolicyPath: /srv/internal/global-policy.xml
			    customTrustedLists:
			      - name: local-list
			        source: file:///srv/internal/local-list.xml
			      - name: pinned-list
			        source: https://tl.example.org/lists/pinned-list.xml
			        signingCertPath: /srv/internal/pinned-signer.pem
			profiles:
			  inline:
			    - name: archival
			      validation:
			        customPolicyPath: /srv/internal/archival-policy.xml
			""".trimIndent(),
		)
		val trustedLists = listOf(
			"\"local-list.xml\"",
			"\"pinned-signer.pem\"",
			"\"https://tl.example.org/lists/pinned-list.xml\"",
		)
		testApplication {
			application {
				module(
					ServerConfig(
						listen = ListenConfig(host = "127.0.0.1"),
						operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
						cors = CorsConfig(allowedOrigins = listOf("*")),
						signingConfigFile = signingFile.toString(),
						trustStoreDir = tempdir().toString(),
					),
				)
			}

			mapOf(
				"global" to trustedLists + "\"global-policy.xml\"",
				"profiles" to listOf("\"archival-policy.xml\""),
				"profiles/archival" to listOf("\"archival-policy.xml\""),
				"resolved" to trustedLists + "\"global-policy.xml\"",
				"resolved?profile=archival" to trustedLists + "\"archival-policy.xml\"",
			).forEach { (path, names) ->
				withClue(path) {
					val response = client.get("/api/v1/config/$path")
					response.status shouldBe HttpStatusCode.OK
					val body = response.bodyAsText()
					body shouldNotContain "internal"
					names.forEach { body shouldContain it }
				}
			}
		}
	}
})





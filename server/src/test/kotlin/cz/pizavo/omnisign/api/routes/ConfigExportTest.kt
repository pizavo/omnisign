package cz.pizavo.omnisign.api.routes

import cz.pizavo.omnisign.config.AllowedOperation
import cz.pizavo.omnisign.config.CorsConfig
import cz.pizavo.omnisign.config.ListenConfig
import cz.pizavo.omnisign.config.OperationsConfig
import cz.pizavo.omnisign.config.ServerConfig
import cz.pizavo.omnisign.module
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import java.io.ByteArrayInputStream
import java.security.KeyStore
import java.util.zip.ZipInputStream
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

/**
 * Verifies that `GET /api/v1/config/export` leaves the server's internals out of the archive it
 * hands out, and keeps the rest of the policy and the trusted certificates.
 */
class ConfigExportTest : FunSpec({

	val policyDir = tempdir().toPath()
	val trustDir = tempdir().toPath()

	val certificate = KeyStore.getInstance("PKCS12").run {
		ConfigExportTest::class.java.getResourceAsStream("/e2e/signer.test.p12")!!
			.use { load(it, "test1234".toCharArray()) }
		getCertificateChain("key").last().encoded
	}
	policyDir.resolve("ca.der").writeBytes(certificate)

	val signingFile = policyDir.resolve("signing.yml")
	signingFile.writeText(
		"""
		global:
		  defaultHashAlgorithm: SHA384
		  customPkcs11Libraries:
		    - name: hsm
		      path: /opt/hsm/lib/libhsm.so
		  validation:
		    policyType: CUSTOM_FILE
		    customPolicyPath: /srv/omnisign/policy.xml
		    customTrustedLists:
		      - name: local-list
		        source: file:///srv/omnisign/local-list.xml
		      - name: pinned-list
		        source: https://tl.example.org/pinned-list.xml
		        signingCertPath: /srv/omnisign/pinned-signer.pem
		      - name: web-list
		        source: https://tl.example.org/web-list.xml
		    trustedCertificates:
		      - path: ca.der
		        type: CA
		profiles:
		  inline:
		    - name: archival
		      description: Long-term archival
		      validation:
		        customPolicyPath: /srv/omnisign/archival-policy.xml
		""".trimIndent(),
	)

	/** The entries of the ZIP [bytes], each name with its content. */
	fun unzip(bytes: ByteArray): Map<String, ByteArray> {
		val entries = LinkedHashMap<String, ByteArray>()
		ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
			var entry = zip.nextEntry
			while (entry != null) {
				entries[entry.name] = zip.readBytes()
				entry = zip.nextEntry
			}
		}
		return entries
	}

	test("the export leaves out the PKCS#11 libraries and the server's paths, and keeps the rest") {
		testApplication {
			application {
				module(
					ServerConfig(
						listen = ListenConfig(host = "127.0.0.1"),
						operations = OperationsConfig(allowed = setOf(AllowedOperation.VALIDATE)),
						cors = CorsConfig(allowedOrigins = listOf("*")),
						signingConfigFile = signingFile.toString(),
						trustStoreDir = trustDir.toString(),
					),
				)
			}
			val response = client.get("/api/v1/config/export")
			response.status shouldBe HttpStatusCode.OK
			val entries = unzip(response.readRawBytes())
			val config = entries.getValue("config.json").decodeToString()

			listOf(
				"libhsm.so",
				"/srv/omnisign/policy.xml",
				"archival-policy.xml",
				"local-list",
				"pinned-list",
				"pinned-signer.pem",
				"ca.der",
			).forEach { config shouldNotContain it }

			config shouldContain "SHA384"
			config shouldContain "CUSTOM_FILE"
			config shouldContain "https://tl.example.org/web-list.xml"
			config shouldContain "Long-term archival"
			entries.keys.filter { it.startsWith("trusted-certs/") } shouldHaveSize 1
			entries.getValue("trust-manifest.json").decodeToString() shouldContain "\"CA\""
		}
	}
})

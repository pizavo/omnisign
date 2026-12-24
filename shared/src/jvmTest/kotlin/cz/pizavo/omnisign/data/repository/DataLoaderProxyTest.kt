package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.service.CredentialStore
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import java.net.ServerSocket

/**
 * Verifies that every DSS data loader [DssServiceFactory] and [TrustedSourceRegistry] build goes
 * through the proxy the JVM's proxy properties name, as an operator sets them in `JAVA_TOOL_OPTIONS`:
 * the timestamp source, the OCSP and CRL sources of each verifier that fetches revocation data, a
 * trusted list's download and an issuer's download.
 *
 * The properties point at a [FakeHttpProxy] on the loopback interface, and every target is a port
 * there that nothing listens on, so a loader that went direct would fail to connect, and nothing
 * leaves the machine. `http.nonProxyHosts` is set empty, so that the loopback targets are not
 * bypassed as the JDK's default list would have them. `https.proxyHost` names the fake proxy too,
 * and the trusted lists are cached in a directory of the spec's own, so that nothing the factory
 * might download over `https` leaves the machine either.
 */
class DataLoaderProxyTest : FunSpec({

	val proxy = FakeHttpProxy(body = ISSUER)
	val target = "http://127.0.0.1:${ServerSocket(0).use { it.localPort }}"
	val cacheDir = tempdir()
	val factory = DssServiceFactory(
		mockk<CredentialStore>(relaxed = true),
		TrustedSourceRegistry(cacheDirectory = { cacheDir }, fetchTimeoutMillis = TIMEOUT_MS),
	)
	val saved = PROXY_PROPERTIES.associateWith { System.getProperty(it) }

	beforeSpec {
		System.setProperty("http.proxyHost", proxy.host)
		System.setProperty("http.proxyPort", proxy.port.toString())
		System.setProperty("https.proxyHost", proxy.host)
		System.setProperty("https.proxyPort", proxy.port.toString())
		System.setProperty("http.nonProxyHosts", "")
	}

	afterSpec {
		saved.forEach { (key, value) ->
			if (value == null) System.clearProperty(key) else System.setProperty(key, value)
		}
		proxy.close()
	}

	val config = ResolvedConfig(
		hashAlgorithm = HashAlgorithm.SHA256,
		encryptionAlgorithm = null,
		signatureLevel = SignatureLevel.PADES_BASELINE_B,
		timestampServer = null,
		ocsp = OcspConfig(timeout = TIMEOUT_MS),
		crl = CrlConfig(timeout = TIMEOUT_MS),
		validation = ValidationConfig(checkRevocation = true, useEuLotl = false),
	)
	val leaf = DataLoaderTimeoutTest.certificateWithRevocationAt(target)
	val issuer = DataLoaderTimeoutTest.selfSignedCertificate()
	val anchors = listOf(DataLoaderTimeoutTest.trustAnchor(issuer))

	test("a timestamp source sends its request through the proxy the JVM's properties name") {
		val source = factory.buildTspSource(TimestampServerConfig(url = "$target/tsa", timeout = TIMEOUT_MS))

		runCatching { source.getTimeStampResponse(DigestAlgorithm.SHA256, ByteArray(32)) }

		proxy.requests shouldContain "POST $target/tsa HTTP/1.1"
	}

	test("every verifier that fetches revocation data asks the OCSP responder and the CRL's host through the proxy") {
		mapOf(
			"signing" to factory.buildSigningCertificateVerifier(config, anchors).verifier,
			"extension" to factory.buildExtendCertificateVerifier(config, anchors).verifier,
			"validation" to factory.buildValidationCertificateVerifier(config, anchors).verifier,
		).forEach { (name, verifier) ->
			withClue(name) {
				val before = proxy.requests.size
				runCatching { verifier.ocspSource.getRevocationToken(leaf, issuer) }
				runCatching { verifier.crlSource.getRevocationToken(leaf, issuer) }

				val sent = proxy.requests.drop(before)
				sent shouldContain "POST $target/ocsp HTTP/1.1"
				sent shouldContain "GET $target/ca.crl HTTP/1.1"
			}
		}
	}

	test("a trusted list is downloaded through the proxy") {
		val listCache = tempdir()
		val registry = TrustedSourceRegistry(cacheDirectory = { listCache }, fetchTimeoutMillis = TIMEOUT_MS)
		val withList = config.copy(
			validation = config.validation.copy(
				customTrustedLists = listOf(CustomTrustedListConfig("proxied-tl", "$target/tl.xml", null)),
			),
		)

		runCatching { registry.composeInto(CommonCertificateVerifier(), withList) }

		proxy.requests shouldContain "GET $target/tl.xml HTTP/1.1"
	}

	test("an issuer is downloaded through the proxy where internal addresses are allowed") {
		AiaDataLoader(TIMEOUT_MS, allowPrivateAddresses = true).get("$target/issuer.cer") shouldBe ISSUER

		proxy.requests shouldContain "GET $target/issuer.cer HTTP/1.1"
	}

	test("where internal addresses are not allowed, an issuer on one is not asked for through the proxy either") {
		val before = proxy.requests.size

		val error = shouldThrow<DSSExternalResourceException> {
			AiaDataLoader(TIMEOUT_MS, allowPrivateAddresses = false).get("$target/internal.cer")
		}

		error.message shouldContain "internal address"
		proxy.requests.drop(before).shouldBeEmpty()
	}
}) {
	companion object {
		/** The timeout every loader gets, in milliseconds: the proxy answers at once. */
		private const val TIMEOUT_MS = 5_000

		/** What the proxy answers each request with, standing in for an issuer certificate. */
		private val ISSUER = byteArrayOf(0x30, 0x03, 0x02, 0x01, 0x01)

		/** The JVM properties the spec sets, restored after it. */
		private val PROXY_PROPERTIES =
			listOf("http.proxyHost", "http.proxyPort", "https.proxyHost", "https.proxyPort", "http.nonProxyHosts")
	}
}

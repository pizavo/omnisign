package cz.pizavo.omnisign.domain.model.parameters

import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.CrlConfig
import cz.pizavo.omnisign.domain.model.config.service.HttpProxyConfig
import cz.pizavo.omnisign.domain.model.config.service.OcspConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.value.sensitive
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

/**
 * Verifies that [SigningParameters] prints none of the passwords it carries, its own or those of the configuration
 * it was resolved with, and that it tells an empty keystore password from none and one chosen certificate from
 * another.
 */
class SigningParametersTest : FunSpec({

	test("toString prints neither the keystore's password nor the timestamp server's nor the proxy's") {
		val config = ResolvedConfig(
			hashAlgorithm = HashAlgorithm.SHA256,
			encryptionAlgorithm = null,
			signatureLevel = SignatureLevel.PADES_BASELINE_T,
			timestampServer = TimestampServerConfig(
				url = "https://tsa.example/tsr", username = "alice", runtimePassword = "tsa-s3cret".sensitive(),
			),
			ocsp = OcspConfig(),
			crl = CrlConfig(),
			validation = ValidationConfig(),
			proxy = HttpProxyConfig(
				host = "proxy.example", port = 3128, username = "bob", runtimePassword = "proxy-s3cret".sensitive(),
			),
		)

		val printed = SigningParameters(
			inputBytes = byteArrayOf(1),
			inputName = "contract.pdf",
			keystoreFile = "signer.p12",
			keystorePassword = "keystore-s3cret".sensitive(),
			resolvedConfig = config,
		).toString()

		printed shouldContain "signer.p12"
		printed shouldContain "proxy.example"
		printed shouldNotContain "s3cret"
	}

	test("an empty keystore password is not the same as none") {
		val none = SigningParameters(inputBytes = byteArrayOf(1), inputName = "contract.pdf")

		none.copy(keystorePassword = "".sensitive()) shouldNotBe none
	}

	test("two certificates that share an alias are told apart by their fingerprints") {
		val first = SigningParameters(
			inputBytes = byteArrayOf(1), inputName = "contract.pdf", certificateAlias = "Jan-1f@card",
			certificateFingerprint = "aa",
		)

		first.copy(certificateFingerprint = "bb") shouldNotBe first
		first.copy(inputBytes = byteArrayOf(1)) shouldBe first
		first.copy(inputBytes = byteArrayOf(1)).hashCode() shouldBe first.hashCode()
	}
})

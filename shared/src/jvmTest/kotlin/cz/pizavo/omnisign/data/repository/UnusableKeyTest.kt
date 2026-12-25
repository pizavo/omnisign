package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.spi.DSSSecurityProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.security.InvalidKeyException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.InvalidKeySpecException
import java.security.spec.X509EncodedKeySpec

/**
 * Verifies [UnusableKey]: nothing verifies a signature with it or reads the key out of it, and it is told apart
 * from other keys by its encoding.
 */
class UnusableKeyTest : FunSpec({

	val info = CostlyKeys().rsa()
	val key = UnusableKey(info, "RSA")

	test("no algorithm verifies a signature with it") {
		mapOf(
			"SHA256withRSA" to "RSA",
			"SHA256withRSAandMGF1" to "RSASSA-PSS",
			"SHA256withECDSA" to "EC",
			"SHA256withDSA" to "DSA",
		).forEach { (signature, algorithm) ->
			withClue(signature) {
				shouldThrow<InvalidKeyException> {
					Signature.getInstance(signature, DSSSecurityProvider.getSecurityProvider())
						.initVerify(UnusableKey(info, algorithm))
				}
			}
		}
	}

	test("neither BouncyCastle nor the JDK reads the key out of its encoding") {
		BouncyCastleProvider.getPublicKey(SubjectPublicKeyInfo.getInstance(key.encoded)).shouldBeNull()
		shouldThrow<InvalidKeySpecException> {
			KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(key.encoded))
		}
	}

	test("it says what the certificate says, but in no format") {
		key.algorithm shouldBe "RSA"
		key.format.shouldBeNull()
		val encoded = SubjectPublicKeyInfo.getInstance(key.encoded)
		encoded.algorithm.parameters shouldBe info.algorithm
		encoded.publicKeyData.bytes shouldBe info.publicKeyData.bytes
		key.toString() shouldBe "RSA key that takes too long to use"
	}

	test("two of them are the same when the certificates hold the same key") {
		val same = UnusableKey(SubjectPublicKeyInfo.getInstance(info.encoded), "RSA")
		same shouldBe key
		same.hashCode() shouldBe key.hashCode()
		val other = UnusableKey(CostlyKeys().rsa(modulusBits = 1024), "RSA")
		other shouldNotBe key
		other.hashCode() shouldNotBe key.hashCode()
		key.equals("RSA") shouldBe false
	}

	test("changing the encoding it returns does not change the key") {
		key.encoded.fill(0)
		key shouldBe UnusableKey(info, "RSA")
	}
})

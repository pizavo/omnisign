package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.spi.DSSSecurityProvider
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.apache.pdfbox.pdmodel.encryption.SecurityProvider
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.X509ObjectIdentifiers
import org.bouncycastle.asn1.x9.ECNamedCurveTable
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import org.bouncycastle.jcajce.provider.util.AsymmetricKeyInfoConverter
import org.bouncycastle.jcajce.util.BCJcaJceHelper
import org.bouncycastle.jce.provider.BouncyCastleProvider
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import kotlin.time.Duration

/**
 * Verifies which public keys [LimitedKeyConverter] refuses to have read, and that every other one is read as
 * BouncyCastle reads it.
 */
class LimitedKeyConverterTest : FunSpec({

	beforeSpec { LimitedKeyConverter.install() }

	val keys = CostlyKeys()

	/** The names of [keys] that take too long to use, by their algorithm. */
	fun unusable(keys: Map<String, SubjectPublicKeyInfo>): Map<String, String> = keys.mapValues { (_, key) ->
		(runCatching { BouncyCastleProvider.getPublicKey(key) }.getOrNull() as? UnusableKey)?.algorithm
	}.filterValues { it != null }.mapValues { it.value!! }

	test("a key of the largest size is still read, and one above it is not") {
		unusable(
			mapOf(
				"RSA-8192" to keys.rsa(modulusBits = 8192),
				"RSA, exponent of 256 bits" to keys.rsa(modulusBits = 3072, exponentBits = 256),
				"large RSA, exponent of 64 bits" to keys.rsa(modulusBits = 3073, exponentBits = 64),
				"DSA" to keys.dsa(8192, 512),
				"DH" to keys.diffieHellman(PKCSObjectIdentifiers.dhKeyAgreement, 8192, 8192),
				"X9.42 DH" to keys.diffieHellman(X9ObjectIdentifiers.dhpublicnumber, 8192, 8192, 8192),
				"prime curve" to keys.onOwnCurve("P-256", orderBits = 257),
				"binary curve" to keys.onOwnCurve("B-283", orderBits = 284),
				"Ukrainian curve" to keys.ukrainian(named = true),
			)
		) shouldBe emptyMap()
		unusable(
			mapOf(
				"RSA-8193" to keys.rsa(modulusBits = 8193),
				"RSA, exponent of 257 bits" to keys.rsa(exponentBits = 257),
				"large RSA, exponent of 65 bits" to keys.rsa(modulusBits = 3073, exponentBits = 65),
				"RSA for signatures" to keys.rsa(exponentBits = 257, algorithm = PKCSObjectIdentifiers.id_RSASSA_PSS),
				"RSA of X.509" to keys.rsa(exponentBits = 257, algorithm = X509ObjectIdentifiers.id_ea_rsa),
				"RSA for encryption" to keys.rsa(exponentBits = 257, algorithm = PKCSObjectIdentifiers.id_RSAES_OAEP),
				"DSA" to keys.dsa(8193, 256),
				"DSA, subgroup" to keys.dsa(2048, 513),
				"DH" to keys.diffieHellman(PKCSObjectIdentifiers.dhKeyAgreement, 8193, 2),
				"X9.42 DH, subgroup" to keys.diffieHellman(X9ObjectIdentifiers.dhpublicnumber, 2048, 2048, 8193),
				"prime curve" to keys.onOwnCurve("P-256", orderBits = 258),
				"binary curve" to keys.onOwnCurve("B-283", orderBits = 285),
				"binary curve of an even degree" to keys.onOwnCurve("c2pnb176w1"),
				"Ukrainian curve" to keys.ukrainian(named = false),
			)
		) shouldBe mapOf(
			"RSA-8193" to "RSA",
			"RSA, exponent of 257 bits" to "RSA",
			"large RSA, exponent of 65 bits" to "RSA",
			"RSA for signatures" to "RSASSA-PSS",
			"RSA of X.509" to "RSA",
			"RSA for encryption" to "RSA",
			"DSA" to "DSA",
			"DSA, subgroup" to "DSA",
			"DH" to "DH",
			"X9.42 DH, subgroup" to "DH",
			"prime curve" to "EC",
			"binary curve" to "EC",
			"binary curve of an even degree" to "EC",
			"Ukrainian curve" to "DSTU4145",
		)
	}

	test("every ordinary key is read as BouncyCastle reads it") {
		/** A key of the JDK for [algorithm], of [size] bits if it has one. */
		fun generated(algorithm: String, size: Int? = null): SubjectPublicKeyInfo {
			val generator = KeyPairGenerator.getInstance(algorithm).apply { size?.let { initialize(it) } }
			return SubjectPublicKeyInfo.getInstance(generator.generateKeyPair().public.encoded)
		}
		val ordinary = buildMap {
			ECNamedCurveTable.getNames().asSequence().forEach { put("the curve $it", keys.onNamedCurve(it.toString())) }
			listOf("P-256", "P-384", "P-521", "brainpoolP512r1", "B-571").forEach {
				put("the curve $it, spelt out", keys.onOwnCurve(it))
			}
			listOf(1024, 2048, 3072, 4096).forEach { put("RSA-$it", keys.rsa(modulusBits = it)) }
			listOf(
				PKCSObjectIdentifiers.id_RSASSA_PSS,
				PKCSObjectIdentifiers.id_RSAES_OAEP,
				X509ObjectIdentifiers.id_ea_rsa,
			).forEach { put("RSA as $it", keys.rsa(algorithm = it)) }
			put("DSA", generated("DSA", 2048))
			put("DH", generated("DH", 2048))
			listOf("Ed25519", "Ed448", "X25519").forEach { put(it, generated(it)) }
		}
		ordinary.size shouldBeGreaterThan 60
		BouncyCastleProvider()
		val read = ordinary.mapValues { BouncyCastleProvider.getPublicKey(it.value) }

		LimitedKeyConverter.install()

		ordinary.forEach { (name, key) ->
			withClue(name) {
				val expected = read.getValue(name)
				expected.shouldNotBeInstanceOf<UnusableKey>()
				BouncyCastleProvider.getPublicKey(key) shouldBe expected
			}
		}
	}

	test("a key that is not well-formed is left to BouncyCastle, which refuses it") {
		val malformed = listOf(
			PKCSObjectIdentifiers.rsaEncryption, X9ObjectIdentifiers.id_dsa, X9ObjectIdentifiers.id_ecPublicKey,
		).map { SubjectPublicKeyInfo(AlgorithmIdentifier(it), byteArrayOf(1, 2, 3)) }

		malformed.forEach { key ->
			withClue(key.algorithm.algorithm.id) { shouldThrow<IOException> { BouncyCastleProvider.getPublicKey(key) } }
		}
	}

	test("the time of the document is checked before each key") {
		val original = mockk<AsymmetricKeyInfoConverter>()
		val converter = LimitedKeyConverter(original, "RSA") { false }

		shouldThrow<DocumentTooCostlyError> {
			DocumentWork(DocumentWorkLimits(Duration.ZERO), WorkClock()).run { converter.generatePublic(keys.rsa()) }
		}

		verify(exactly = 0) { original.generatePublic(any()) }
	}

	test("the original converter is asked for private keys and for the keys that are not too costly") {
		val privateKey = mockk<PrivateKey>()
		val publicKey = mockk<PublicKey>()
		val original = mockk<AsymmetricKeyInfoConverter> {
			every { generatePrivate(any()) } returns privateKey
			every { generatePublic(any()) } returns publicKey
		}
		val converter = LimitedKeyConverter(original, "RSA") { false }

		converter.generatePrivate(mockk<PrivateKeyInfo>()) shouldBeSameInstanceAs privateKey
		converter.generatePublic(keys.rsa()) shouldBeSameInstanceAs publicKey
	}

	test("the limits come back after another provider was created, and are there once") {
		val provider = DSSSecurityProvider.getSecurityProvider().shouldBeInstanceOf<BouncyCastleProvider>()

		/** What reads the RSA keys at the moment. */
		fun converter() = provider.getKeyInfoConverter(PKCSObjectIdentifiers.rsaEncryption)

		BouncyCastleProvider()
		converter().shouldNotBeInstanceOf<LimitedKeyConverter>()

		LimitedKeyConverter.install()
		val installed = converter().shouldBeInstanceOf<LimitedKeyConverter>()

		LimitedKeyConverter.install()
		converter() shouldBeSameInstanceAs installed
	}

	test("what PDFBox and BouncyCastle create for themselves later does not put the original converters back") {
		val provider = DSSSecurityProvider.getSecurityProvider().shouldBeInstanceOf<BouncyCastleProvider>()
		SecurityProvider.setProvider(null)

		LimitedKeyConverter.install()

		SecurityProvider.getProvider() shouldBeSameInstanceAs provider
		BCJcaJceHelper()
		provider.getKeyInfoConverter(PKCSObjectIdentifiers.rsaEncryption).shouldBeInstanceOf<LimitedKeyConverter>()
	}

	val sizes = listOf("rsa", "dsa", "dh").map { "org.bouncycastle.$it.max_size" }
	val signingTime = "org.bouncycastle.tsp.allow_inconsistent_signing_time"

	/** Run [block] while neither [sizes] nor [signingTime] is set. */
	fun withoutSettings(block: () -> Unit) {
		val names = sizes + signingTime
		val earlier = names.associateWith { System.getProperty(it) }
		try {
			names.forEach(System::clearProperty)
			block()
		} finally {
			earlier.forEach { (name, value) ->
				if (value == null) System.clearProperty(name) else System.setProperty(name, value)
			}
		}
	}

	test("an app that starts limits the sizes BouncyCastle accepts, unless a limit was set, and what its keys are") {
		withoutSettings {
			System.setProperty(sizes.last(), "4096")
			val provider = BouncyCastleProvider()

			LimitedKeyConverter.installAtStart()

			sizes.map(System::getProperty) shouldBe listOf("8192", "8192", "4096")
			provider.getKeyInfoConverter(PKCSObjectIdentifiers.rsaEncryption).shouldBeInstanceOf<LimitedKeyConverter>()
		}
	}

	test("an app that starts has timestamps read whatever their signing time, unless that was decided otherwise") {
		listOf(null to "true", "false" to "false").forEach { (set, kept) ->
			withoutSettings {
				set?.let { System.setProperty(signingTime, it) }

				LimitedKeyConverter.installAtStart()

				System.getProperty(signingTime) shouldBe kept
			}
		}
	}
})

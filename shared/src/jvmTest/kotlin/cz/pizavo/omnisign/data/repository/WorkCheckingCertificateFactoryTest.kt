package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.spi.DSSASN1Utils
import eu.europa.esig.dss.spi.DSSUtils
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.apache.pdfbox.pdmodel.encryption.SecurityProvider
import org.bouncycastle.cert.X509CertificateHolder
import org.bouncycastle.cms.CMSProcessableByteArray
import org.bouncycastle.cms.CMSSignedDataGenerator
import org.bouncycastle.jcajce.util.BCJcaJceHelper
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.util.CollectionStore
import eu.europa.esig.dss.spi.DSSSecurityProvider
import java.io.InputStream
import java.security.Provider
import java.security.Security
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that DSS reads every certificate through a [WorkCheckingCertificateFactory], and that this refuses
 * those that take too long to work with, in whatever form they come.
 */
class WorkCheckingCertificateFactoryTest : FunSpec({

	val costly = CostlyDocuments()
	val ordinary = costly.trustAnchor
	val accented = costly.certificateNamed("a" + "\u0301".repeat(1_000))

	/** [certificate] as text. */
	fun pem(certificate: ByteArray): ByteArray =
		DSSUtils.convertToPEM(DSSUtils.loadCertificate(certificate)).toByteArray()

	/** [certificate] in a PKCS#7 bundle. */
	fun bundle(certificate: ByteArray): ByteArray = CMSSignedDataGenerator()
		.apply { addCertificates(CollectionStore(listOf(X509CertificateHolder(certificate)))) }
		.generate(CMSProcessableByteArray(ByteArray(0))).encoded

	/** The ways in which DSS reads a certificate, by name, each with how it wants one. */
	val ways = mapOf<String, Pair<(ByteArray) -> ByteArray, (ByteArray) -> ByteArray>>(
		"DER" to Pair({ it }, { DSSUtils.loadCertificate(it).encoded }),
		"PEM" to Pair(::pem) { DSSUtils.loadCertificate(it).encoded },
		"a bundle" to Pair(::bundle) { DSSUtils.loadCertificateFromP7c(it).single().encoded },
		"a part of a signature" to Pair({ it }, { DSSASN1Utils.getCertificate(X509CertificateHolder(it)).encoded }),
	)

	test("a certificate that takes no longer than the document may is read as it is") {
		ways.forEach { (name, way) ->
			val (prepare, read) = way
			withClue(name) {
				val prepared = prepare(ordinary)
				DocumentWork(DocumentWorkLimits(1.seconds), WorkClock()).run { read(prepared) } shouldBe ordinary
			}
		}
	}

	test("a certificate that takes longer than the document may ends the operation") {
		ways.forEach { (name, way) ->
			val (prepare, read) = way
			withClue(name) {
				val prepared = prepare(accented)
				DocumentWork(DocumentWorkLimits(11.milliseconds), WorkClock()).run { read(prepared) } shouldBe accented
				shouldThrow<DocumentTooCostlyError> {
					DocumentWork(DocumentWorkLimits(10.milliseconds), WorkClock()).run { read(prepared) }
				}
			}
		}
	}

	test("what could take longer to read than the document may is not read at all") {
		val factory = WorkCheckingCertificateFactory()
		listOf<(InputStream) -> Any>(
			factory::engineGenerateCertificate, factory::engineGenerateCertificates,
		).forEach { read ->
			val input = ByteArray(1_000_000).inputStream()

			shouldThrow<DocumentTooCostlyError> {
				DocumentWork(DocumentWorkLimits(2.seconds), WorkClock()).run { read(input) }
			}
			input.available() shouldBe 1_000_000
			shouldThrow<CertificateException> {
				DocumentWork(DocumentWorkLimits(3.seconds), WorkClock()).run { read(input) }
			}
		}
	}

	test("the certificates it returns go on checking the work") {
		DSSUtils.loadCertificate(ordinary).certificate.shouldBeInstanceOf<WorkCheckingCertificate>()
		DSSUtils.loadCertificateFromP7c(bundle(ordinary)).single().certificate
			.shouldBeInstanceOf<WorkCheckingCertificate>()
	}

	test("outside the work on a document every certificate is read") {
		ways.values.forEach { (prepare, read) -> read(prepare(accented)) shouldBe accented }
	}

	test("bytes that are no certificate are refused as BouncyCastle refuses them") {
		shouldThrow<CertificateException> {
			WorkCheckingCertificateFactory().engineGenerateCertificate("no certificate".byteInputStream())
		}
		WorkCheckingCertificateFactory().engineGenerateCertificates(ByteArray(0).inputStream()) shouldHaveSize 0
	}

	test("everything that uses BouncyCastle's provider gets the one with this factory, whatever came before") {
		Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME)
		val other = BouncyCastleProvider()
		CertificateFactory.getInstance("X.509", other)
		Security.addProvider(other)
		DSSSecurityProvider.setSecurityProvider(other)
		SecurityProvider.setProvider(other)

		val installed = installLimitedProvider()

		installed.getService("CertificateFactory", "X.509").newInstance(null)
			.shouldBeInstanceOf<WorkCheckingCertificateFactory>()
		Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) shouldBeSameInstanceAs installed
		DSSSecurityProvider.getSecurityProvider() shouldBeSameInstanceAs installed
		SecurityProvider.getProvider() shouldBeSameInstanceAs installed
		BCJcaJceHelper().createCertificateFactory("X.509").provider shouldBeSameInstanceAs installed
	}

	test("once it is there, DSS, PDFBox and each operation leave it in its place") {
		val installed = installLimitedProvider()
		val later = object : Provider("Later", "1", "A provider that comes after it") {}
		Security.addProvider(later)
		try {
			val providers = Security.getProviders().map { it.name }

			installLimitedProvider() shouldBeSameInstanceAs installed
			DSSSecurityProvider.initSystemProviders()
			Security.addProvider(SecurityProvider.getProvider())

			Security.getProviders().map { it.name } shouldBe providers
			Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) shouldBeSameInstanceAs installed
		} finally {
			Security.removeProvider(later.name)
		}
	}
})

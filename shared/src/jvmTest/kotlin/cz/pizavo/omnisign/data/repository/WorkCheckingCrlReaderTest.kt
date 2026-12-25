package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.crl.CRLUtils
import eu.europa.esig.dss.crl.ICRLUtils
import eu.europa.esig.dss.crl.stream.impl.CRLUtilsStreamImpl
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.mockk
import org.bouncycastle.asn1.x509.CRLReason
import org.bouncycastle.cert.X509v2CRLBuilder
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.util.Date
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that a [WorkCheckingCrlReader] reads revocation lists as DSS's own reader does, and ends an operation
 * whose time is used up before each list.
 */
class WorkCheckingCrlReaderTest : FunSpec({

	val pki = LoopbackPki()
	afterSpec { pki.close() }
	val root = pki.root("root")
	val revoked = pki.issue("revoked", root)
	val good = pki.issue("good", root)
	val now = Date()
	val list = X509v2CRLBuilder(JcaX509CertificateHolder(root.certificate).subject, now)
		.setNextUpdate(Date(now.time + 1.days.inWholeMilliseconds))
		.addCRLEntry(revoked.certificate.serialNumber, now, CRLReason.keyCompromise)
		.build(JcaContentSignerBuilder("SHA256withRSA").build(root.privateKey))
		.encoded
	val field = CRLUtils::class.java.declaredFields.single { it.type == ICRLUtils::class.java }
		.apply { isAccessible = true }
	val original = field.get(null)
	afterEach { field.set(null, original) }

	/** An operation with [left] before its time is used up. */
	fun work(left: Duration) = DocumentWork(DocumentWorkLimits(left), WorkClock())

	test("a list is read and searched as DSS does") {
		val reader = WorkCheckingCrlReader()
		val (own, expected) = listOf(reader, CRLUtilsStreamImpl())
			.map { it.buildCRLValidity(it.buildCRLBinary(list), root.token) }

		own.isValid shouldBe true
		own.thisUpdate shouldBe expected.thisUpdate
		own.issuerToken shouldBe root.token
		reader.getRevocationInfo(own, revoked.token.serialNumber).shouldNotBeNull()
		reader.getRevocationInfo(own, good.token.serialNumber).shouldBeNull()
	}

	test("each list ends the operation whose time is used up") {
		val reader = WorkCheckingCrlReader()
		val binary = reader.buildCRLBinary(list)
		val validity = reader.buildCRLValidity(binary, root.token)

		shouldThrow<DocumentTooCostlyError> {
			work(Duration.ZERO).run { reader.buildCRLValidity(binary, root.token) }
		}
		shouldThrow<DocumentTooCostlyError> {
			work(Duration.ZERO).run { reader.getRevocationInfo(validity, revoked.token.serialNumber) }
		}
		work(1.seconds).run {
			reader.buildCRLValidity(binary, root.token).isValid shouldBe true
			reader.getRevocationInfo(validity, revoked.token.serialNumber).shouldNotBeNull()
		}
	}

	test("an operation has DSS read lists through it, and through one instance") {
		field.set(null, CRLUtilsStreamImpl())

		work(1.seconds).run {}
		val installed = field.get(null)
		work(1.seconds).run {}

		installed::class shouldBe WorkCheckingCrlReader::class
		field.get(null) shouldBeSameInstanceAs installed
	}

	test("a reader that something else has set stays") {
		val other = mockk<ICRLUtils>()
		field.set(null, other)

		work(1.seconds).run {}

		field.get(null) shouldBeSameInstanceAs other
	}
})

package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.model.identifier.EncapsulatedRevocationTokenIdentifier
import eu.europa.esig.dss.model.x509.revocation.Revocation
import eu.europa.esig.dss.model.x509.revocation.crl.CRL
import eu.europa.esig.dss.model.x509.revocation.ocsp.OCSP
import eu.europa.esig.dss.spi.validation.RevocationDataVerifier
import eu.europa.esig.dss.spi.validation.TrustAnchorVerifier
import eu.europa.esig.dss.spi.validation.ValidationContext
import eu.europa.esig.dss.spi.x509.revocation.ListRevocationSource
import eu.europa.esig.dss.spi.x509.revocation.OfflineRevocationSource
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import java.lang.reflect.Modifier
import java.util.Date
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that a [WorkCheckingRevocationDataVerifier] judges as DSS's default verifier does, checks the current
 * [DocumentWork] for each certificate, and puts a check between the revocation data of two signatures.
 */
class WorkCheckingRevocationDataVerifierTest : FunSpec({

	val pki = LoopbackPki()
	afterSpec { pki.close() }
	val root = pki.root("root")
	val leaf = pki.issue("leaf", root)

	/** The settings of [verifier], by the name of the field that holds each. */
	fun settings(verifier: RevocationDataVerifier): Map<String, Any?> =
		RevocationDataVerifier::class.java.declaredFields
			.filterNot { Modifier.isStatic(it.modifiers) }
			.associate { field -> field.name to field.apply { isAccessible = true }.get(verifier) }

	/** A source of a signature that carries [lists] revocation lists. */
	fun <R : Revocation> source(lists: Int): OfflineRevocationSource<R> {
		val binaries = List(lists) { mockk<EncapsulatedRevocationTokenIdentifier<R>>() }.toSet()
		return mockk { every { allRevocationBinaries } returns binaries }
	}

	/** A validation of a document whose signatures have [crls] and [ocsps]. */
	fun context(
		crls: List<OfflineRevocationSource<CRL>> = emptyList(),
		ocsps: List<OfflineRevocationSource<OCSP>> = emptyList(),
	): ValidationContext = mockk {
		every { documentCRLSource } returns ListRevocationSource<CRL>().apply { addAll(crls) }
		every { documentOCSPSource } returns ListRevocationSource<OCSP>().apply { addAll(ocsps) }
	}

	/** An operation with [left] before its time is used up. */
	fun work(left: Duration = 10.seconds) = DocumentWork(DocumentWorkLimits(left), WorkClock())

	test("it has the settings of DSS's default verifier") {
		settings(WorkCheckingRevocationDataVerifier()) shouldBe
			settings(RevocationDataVerifier.createDefaultRevocationDataVerifier())
	}

	test("it trusts what the validation that asks trusts, and lets the next one set its own judge") {
		val verifier = WorkCheckingRevocationDataVerifier()
		val now = Date()
		val (trusting, distrusting) = listOf(true, false).map { trusted ->
			mockk<TrustAnchorVerifier> {
				every { isTrustedAtTime(leaf.token, now, Context.REVOCATION) } returns trusted
			}
		}

		verifier.isRevocationDataSkip(leaf.token, now) shouldBe false
		verifier.trustAnchorVerifier = trusting
		verifier.isRevocationDataSkip(leaf.token, now) shouldBe true
		verifier.trustAnchorVerifier.shouldBeNull()
		verifier.trustAnchorVerifier = distrusting
		verifier.isRevocationDataSkip(leaf.token, now) shouldBe false
	}

	test("a certificate without a time to judge it at is judged as DSS does") {
		val verifier = WorkCheckingRevocationDataVerifier()
		verifier.trustAnchorVerifier = mockk {
			every { isTrustedAtTime(any(), null, Context.REVOCATION) } returns false
		}

		shouldNotThrowAny { work().run { verifier.isRevocationDataSkip(leaf.token, null) } } shouldBe false
		shouldNotThrowAny { work().run { verifier.isRevocationDataSkip(root.token, null) } } shouldBe true
	}

	test("each certificate ends the operation whose time is used up") {
		val verifier = WorkCheckingRevocationDataVerifier()

		shouldThrow<DocumentTooCostlyError> {
			work(Duration.ZERO).run { verifier.isRevocationDataSkip(leaf.token, Date()) }
		}
	}

	test("the time that all revocation lists of the document take counts before they are checked") {
		val verifier = WorkCheckingRevocationDataVerifier()
		verifier.setValidationContext(context(crls = listOf(source(30), source(70)), ocsps = listOf(source(500))))

		work(500.milliseconds + 1.nanoseconds).run { verifier.isRevocationDataSkip(leaf.token, Date()) }
		shouldThrow<DocumentTooCostlyError> {
			work(500.milliseconds).run { verifier.isRevocationDataSkip(leaf.token, Date()) }
		}
	}

	test("a check follows the source of each signature, once, also where a source comes later") {
		val verifier = WorkCheckingRevocationDataVerifier()
		val crls = List(3) { source<CRL>(1) }
		val ocsps = List(2) { source<OCSP>(1) }
		val context = context(crls.take(2), ocsps)
		verifier.setValidationContext(context)

		work().run { repeat(2) { verifier.isRevocationDataSkip(leaf.token, Date()) } }
		val between = context.documentCRLSource.sources[1]
		context.documentCRLSource.sources shouldContainExactly listOf(crls[0], between, crls[1], between)
		context.documentOCSPSource.sources.filter { it in ocsps } shouldContainExactly ocsps
		context.documentOCSPSource.sources.size shouldBe 4

		context.documentCRLSource.add(crls[2])
		work().run { verifier.isRevocationDataSkip(leaf.token, Date()) }
		context.documentCRLSource.sources shouldContainExactly
			listOf(crls[0], between, crls[1], between, crls[2], between)
	}

	test("the revocation lists are counted once, and not again for each certificate") {
		val verifier = WorkCheckingRevocationDataVerifier()
		val signature = source<CRL>(1)
		val context = context(crls = listOf(signature), ocsps = listOf(source(1), source(1)))
		verifier.setValidationContext(context)
		settings(verifier)["validationContext"] shouldBe context

		work().run { repeat(5) { verifier.isRevocationDataSkip(leaf.token, Date()) } }

		verify(exactly = 1) { signature.allRevocationBinaries }
	}

	test("the next validation is prepared as well, even with as many sources") {
		val verifier = WorkCheckingRevocationDataVerifier()
		val validations = List(2) { context(crls = listOf(source(1), source(1)), ocsps = listOf(source(1))) }

		validations.forEach { context ->
			verifier.setValidationContext(context)
			work().run { verifier.isRevocationDataSkip(leaf.token, Date()) }
		}

		validations.map { it.documentCRLSource.sources.size } shouldContainExactly listOf(4, 4)
	}

	test("a check between two sources has no revocation data and ends the operation whose time is used up") {
		val verifier = WorkCheckingRevocationDataVerifier()
		val context = context(crls = listOf(source(1)), ocsps = listOf(source(1)))
		verifier.setValidationContext(context)
		work().run { verifier.isRevocationDataSkip(leaf.token, Date()) }

		listOf(context.documentCRLSource.sources.last(), context.documentOCSPSource.sources.last()).forEach { check ->
			check.isEmpty shouldBe true
			check.getRevocationTokens(leaf.token, root.token).shouldBeEmpty()
			work().run { check.getRevocationTokens(leaf.token, root.token) }.shouldBeEmpty()
			shouldThrow<DocumentTooCostlyError> {
				work(Duration.ZERO).run { check.getRevocationTokens(leaf.token, root.token) }
			}
		}
	}

	test("outside an operation it leaves the document's sources as they are") {
		val verifier = WorkCheckingRevocationDataVerifier()
		val context = context(crls = listOf(source(1)))
		verifier.setValidationContext(context)

		verifier.isRevocationDataSkip(leaf.token, Date())

		context.documentCRLSource.sources.size shouldBe 1
	}
})

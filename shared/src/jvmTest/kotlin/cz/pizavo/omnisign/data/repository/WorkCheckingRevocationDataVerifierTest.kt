package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.revocation.Revocation
import eu.europa.esig.dss.model.x509.revocation.crl.CRL
import eu.europa.esig.dss.model.x509.revocation.ocsp.OCSP
import eu.europa.esig.dss.spi.validation.RevocationDataVerifier
import eu.europa.esig.dss.spi.validation.TrustAnchorVerifier
import eu.europa.esig.dss.spi.validation.ValidationContext
import eu.europa.esig.dss.spi.x509.revocation.ListRevocationSource
import eu.europa.esig.dss.spi.x509.revocation.OfflineRevocationSource
import eu.europa.esig.dss.spi.x509.revocation.crl.ExternalResourcesCRLSource
import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import java.lang.reflect.Modifier
import java.util.Date
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Verifies that a [WorkCheckingRevocationDataVerifier] judges as DSS's default verifier does, checks the current
 * [DocumentWork] for each certificate, puts a check between the OCSP answers of two signatures, and tells which
 * certificates DSS found not to be revoked.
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

	/** The source of a signature. */
	fun <R : Revocation> source(): OfflineRevocationSource<R> = mockk()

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

	/** A judge of trust that trusts the leaf at the time [now], and one that does not. */
	fun judges(now: Date): List<TrustAnchorVerifier> = listOf(true, false).map { trusted ->
		mockk { every { isTrustedAtTime(leaf.token, now, Context.REVOCATION) } returns trusted }
	}

	test("it trusts what the validation that asks trusts, and lets the next one set its own judge") {
		val verifier = WorkCheckingRevocationDataVerifier()
		val now = Date()
		val (trusting, distrusting) = judges(now)

		verifier.isRevocationDataSkip(leaf.token, now) shouldBe false
		verifier.trustAnchorVerifier = trusting
		verifier.isRevocationDataSkip(leaf.token, now) shouldBe true
		verifier.trustAnchorVerifier.shouldBeNull()
		verifier.trustAnchorVerifier = distrusting
		verifier.isRevocationDataSkip(leaf.token, now) shouldBe false
	}

	test("the judge that is given for a question stays until its end, whatever judge a validation sets meanwhile") {
		val verifier = WorkCheckingRevocationDataVerifier()
		val now = Date()
		val (trusting, distrusting) = judges(now)

		/** Whether the leaf is trusted while [judge] is the one that is given. */
		fun isTrusted(judge: TrustAnchorVerifier?): Boolean = verifier.judgedBy(judge) {
			verifier.trustAnchorVerifier = distrusting
			verifier.isRevocationDataSkip(leaf.token, now)
		}

		isTrusted(trusting) shouldBe true
		verifier.isRevocationDataSkip(leaf.token, now) shouldBe false
		isTrusted(null) shouldBe false
		shouldThrow<DocumentTooCostlyError> { verifier.judgedBy(trusting) { throw DocumentTooCostlyError("") } }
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

	test("a check follows each source of OCSP answers, once, also where a source comes later") {
		val verifier = WorkCheckingRevocationDataVerifier()
		val ocsps = List(3) { source<OCSP>() }
		val crls = List(2) { source<CRL>() }
		val context = context(crls, ocsps.take(2))
		verifier.setValidationContext(context)
		settings(verifier)["validationContext"] shouldBe context

		work().run { repeat(2) { verifier.isRevocationDataSkip(leaf.token, Date()) } }
		val between = context.documentOCSPSource.sources[1]
		context.documentOCSPSource.sources shouldContainExactly listOf(ocsps[0], between, ocsps[1], between)
		context.documentCRLSource.sources shouldContainExactly crls

		context.documentOCSPSource.add(ocsps[2])
		work().run { verifier.isRevocationDataSkip(leaf.token, Date()) }
		context.documentOCSPSource.sources shouldContainExactly
			listOf(ocsps[0], between, ocsps[1], between, ocsps[2], between)
	}

	test("the next validation is prepared as well, even with as many sources as the last one had in the end") {
		val verifier = WorkCheckingRevocationDataVerifier()
		val validations = listOf(2, 4).map { count -> context(ocsps = List(count) { source() }) }

		validations.forEach { context ->
			verifier.setValidationContext(context)
			work().run { verifier.isRevocationDataSkip(leaf.token, Date()) }
		}

		validations.map { it.documentOCSPSource.sources.size } shouldContainExactly listOf(4, 8)
	}

	test("a check between two sources has no OCSP answers and ends the operation whose time is used up") {
		val verifier = WorkCheckingRevocationDataVerifier()
		val context = context(ocsps = listOf(source()))
		verifier.setValidationContext(context)
		work().run { verifier.isRevocationDataSkip(leaf.token, Date()) }

		val check = context.documentOCSPSource.sources.last()
		check.isEmpty shouldBe true
		check.getRevocationTokens(leaf.token, root.token).shouldBeEmpty()
		work().run { check.getRevocationTokens(leaf.token, root.token) }.shouldBeEmpty()
		shouldThrow<DocumentTooCostlyError> {
			work(Duration.ZERO).run { check.getRevocationTokens(leaf.token, root.token) }
		}
	}

	test("outside an operation it leaves the document's sources as they are") {
		val verifier = WorkCheckingRevocationDataVerifier()
		val context = context(ocsps = listOf(source()))
		verifier.setValidationContext(context)

		verifier.isRevocationDataSkip(leaf.token, Date())

		context.documentOCSPSource.sources.size shouldBe 1
	}

	test("it tells which certificates DSS found not to be revoked each time that it asked") {
		val lab = autoClose(RevocationLab { tempdir() })
		val authority = lab.authority("Authority")
		val issuer = CertificateToken(authority.certificate)
		val (good, weak, revoked, doubted) = List(4) { lab.certificate("Holder $it", authority) }
		val list = lab.revocationList(authority, age = 1, revoked to lab.day(-2))
		val sha1 = lab.revocationList(authority, age = 1, algorithm = "SHA1withRSA")
		val verifier = WorkCheckingRevocationDataVerifier()

		/** The answer that DSS gets when it asks about [holder] while it knows [data]. */
		fun ask(holder: TestPki.Leaf, data: ByteArray?): Boolean {
			val token = CertificateToken(holder.certificate).also { it.isSignedBy(issuer) }
			val known = data?.let { ExternalResourcesCRLSource(InMemoryDocument(it)).getRevocationToken(token, issuer) }
			verifier.setValidationContext(
				mockk(relaxed = true) { every { getRevocationData(token) } returns listOfNotNull(known) },
			)
			return verifier.isCertificateChainValid(listOf(token, issuer), Date(), Context.TIMESTAMP)
		}

		/** The DSS identifier of the certificate of [holder]. */
		fun idOf(holder: TestPki.Leaf): String = CertificateToken(holder.certificate).dssIdAsString

		val (answers, found) = verifier.findingNotRevoked {
			listOf(
				good to list, weak to sha1, revoked to list,
				doubted to list, doubted to null, doubted to list, good to list,
			).map { (holder, data) -> ask(holder, data) }
		}

		answers shouldBe listOf(true, false, false, true, false, true, true)
		found shouldBe setOf(idOf(good))
		verifier.findingNotRevoked { ask(doubted, list) } shouldBe (true to setOf(idOf(doubted)))
		verifier.findingNotRevoked { }.second.shouldBeEmpty()
	}
})

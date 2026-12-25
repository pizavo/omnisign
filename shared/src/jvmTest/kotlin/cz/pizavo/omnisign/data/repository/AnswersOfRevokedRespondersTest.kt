package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.CertificateRevocationWrapper
import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.RevocationWrapper
import eu.europa.esig.dss.diagnostic.TimestampWrapper
import eu.europa.esig.dss.enumerations.RevocationReason
import eu.europa.esig.dss.enumerations.RevocationType
import eu.europa.esig.dss.spi.DSSUtils
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import java.util.Date
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies what [withAnswersOfRevokedResponders] and [isIntactAndTrusted] read from DSS's diagnostic data, whose
 * days are numbered here; [RevokedOcspResponderTest] checks both on documents.
 */
class AnswersOfRevokedRespondersTest : FunSpec({

	/** The start of the day with the [number]. */
	fun day(number: Int) = Date(number * 86_400_000L)

	/**
	 * What a revocation list or an answer of [signer] says of a certificate on the day [made]: that it is good, or
	 * revoked since the day [revoked].
	 */
	fun statement(
		identifier: String,
		signer: CertificateWrapper? = null,
		revoked: Int? = null,
		made: Int = 10,
		why: RevocationReason = RevocationReason.KEY_COMPROMISE,
		known: Boolean = true,
		valid: Boolean = true,
	): CertificateRevocationWrapper = mockk {
		every { id } returns identifier
		every { revocationType } returns if (signer == null) RevocationType.CRL else RevocationType.OCSP
		every { signingCertificate } returns signer
		every { isKnown } returns known
		every { isSignatureValid } returns valid
		every { isRevoked } returns (revoked != null)
		every { revocationDate } returns revoked?.let(::day)
		every { reason } returns why.takeIf { revoked != null }
		every { productionDate } returns day(made)
	}

	/** The certificate [identifier], about which there are [statements]. */
	fun certificate(
		identifier: String,
		vararg statements: CertificateRevocationWrapper,
		trusted: Boolean = false,
		noCheck: Boolean = false,
	): CertificateWrapper = mockk {
		every { id } returns identifier
		every { isTrusted } returns trusted
		every { isIdPkixOcspNoCheck } returns noCheck
		every { certificateRevocationData } returns statements.toList()
	}

	/** The timestamp [identifier] of [authority], made on the day [made], that covers the answers [covered]. */
	fun timestamp(
		identifier: String,
		authority: CertificateWrapper,
		made: Int,
		vararg covered: String,
	): TimestampWrapper = mockk {
		every { id } returns identifier
		every { signingCertificate } returns authority
		every { certificateChain } returns emptyList()
		every { productionTime } returns day(made)
		every { timestampedRevocations } returns covered.map { answer ->
			mockk<RevocationWrapper> { every { id } returns answer }
		}
	}

	/** The diagnostic data of a document with these [certificates] and [timestamps]. */
	fun dataOf(certificates: List<CertificateWrapper>, vararg timestamps: TimestampWrapper): DiagnosticData = mockk {
		every { usedCertificates } returns certificates
		every { timestampList } returns timestamps.toList()
		every { signatures } returns emptyList()
	}

	/** What does not count of the one answer that a responder about which there are [statements] gave. */
	fun refusedOf(
		vararg statements: CertificateRevocationWrapper,
		trusted: Boolean = false,
		noCheck: Boolean = false,
		refused: Map<String, Set<String>> = emptyMap(),
	): Map<String, Set<String>> {
		val responder = certificate("C-responder", *statements, trusted = trusted, noCheck = noCheck)
		val signer = certificate("C-signer", statement("R-answer", responder))
		return dataOf(listOf(signer, responder)).withAnswersOfRevokedResponders(refused) { true }
	}

	val answerRefused = mapOf("C-signer" to setOf("R-answer"))

	test("an answer of a revoked responder is refused, that of any other counts") {
		refusedOf(statement("R-list", revoked = 5)) shouldBe answerRefused
		refusedOf(statement("R-good"), statement("R-list", revoked = 5)) shouldBe answerRefused
		refusedOf(statement("R-list")) shouldBe emptyMap()
		refusedOf() shouldBe emptyMap()
	}

	test("a responder that is trusted, or whose issuer wants no check, is not asked about") {
		refusedOf(statement("R-list", revoked = 5), trusted = true) shouldBe emptyMap()
		refusedOf(statement("R-list", revoked = 5), noCheck = true) shouldBe emptyMap()
	}

	test("what tells nothing of a responder, or was signed by nobody, does not revoke it") {
		refusedOf(statement("R-list", revoked = 5, known = false)) shouldBe emptyMap()
		refusedOf(statement("R-list", revoked = 5, valid = false)) shouldBe emptyMap()
	}

	test("a refused answer does not revoke a responder, and what was refused before stays so") {
		val other = certificate("C-other")
		val before = mapOf("C-responder" to setOf("R-refused"), "C-signer" to setOf("R-old"))

		refusedOf(statement("R-refused", other, revoked = 5), refused = before) shouldBe before
		refusedOf(
			statement("R-refused", other, revoked = 5),
			statement("R-list", revoked = 6),
			refused = before,
		) shouldBe mapOf("C-responder" to setOf("R-refused"), "C-signer" to setOf("R-old", "R-answer"))
	}

	test("a suspension counts until newer data says that the responder is good again") {
		val hold = RevocationReason.CERTIFICATE_HOLD

		refusedOf(statement("R-hold", revoked = 5, made = 6, why = hold)) shouldBe answerRefused
		refusedOf(statement("R-hold", revoked = 5, made = 6, why = hold), statement("R-later", made = 7)) shouldBe
			emptyMap()
		refusedOf(statement("R-hold", revoked = 5, made = 6, why = hold), statement("R-same", made = 6)) shouldBe
			answerRefused
		refusedOf(statement("R-list", revoked = 5, made = 6), statement("R-later", made = 7)) shouldBe answerRefused
	}

	test("a refused answer does not end a suspension, whatever the order in which they are found") {
		val hold = RevocationReason.CERTIFICATE_HOLD
		val revoked = certificate("C-revoked", statement("R-list", revoked = 5))
		val good = certificate("C-good", statement("R-good"))

		/** A responder that was suspended, and then good again as [lifting] said in the answer [name]. */
		fun suspended(name: String, lifting: CertificateWrapper) = certificate(
			"C-$name",
			statement("R-hold-$name", revoked = 5, made = 6, why = hold),
			statement("R-$name", lifting, made = 7),
		)

		/** What does not count when the answer about the signer rests on [chain], the last of which is asked first. */
		fun refusedBehind(vararg chain: CertificateWrapper): Map<String, Set<String>> {
			val signer = certificate("C-signer", statement("R-answer", chain.last()))
			return dataOf(listOf(signer) + chain.reversed()).withAnswersOfRevokedResponders(emptyMap()) { true }
		}

		val first = suspended("first", revoked)
		refusedBehind(revoked, first, suspended("second", first)) shouldBe mapOf(
			"C-first" to setOf("R-first"),
			"C-second" to setOf("R-second"),
			"C-signer" to setOf("R-answer"),
		)
		val sound = suspended("first", good)
		refusedBehind(good, sound, suspended("second", sound)) shouldBe emptyMap()
	}

	test("two responders that say of each other that they are revoked hold nothing up")
		.config(timeout = 1.minutes, blockingTest = true) {
			val ofFirst = mutableListOf<CertificateRevocationWrapper>()
			val first = certificate("C-first").also { every { it.certificateRevocationData } returns ofFirst }
			val second = certificate("C-second", statement("R-second", first, revoked = 5))
			ofFirst += statement("R-first", second, revoked = 5)

			dataOf(listOf(first, second)).withAnswersOfRevokedResponders(emptyMap()) { true } shouldBe
				mapOf("C-first" to setOf("R-first"), "C-second" to setOf("R-second"))
		}

	test("a revocation list is no answer, and a refused answer is not refused twice") {
		val responder = certificate("C-responder", statement("R-list", revoked = 5))
		val list = statement("R-other-list").also { every { it.signingCertificate } returns responder }
		val signer = certificate("C-signer", list, statement("R-answer", responder))
		val refused = mapOf("C-signer" to setOf("R-answer"))

		dataOf(listOf(signer, responder))
			.withAnswersOfRevokedResponders(refused) { true } shouldBeSameInstanceAs refused
	}

	/**
	 * What does not count of the answer that a responder gave which was revoked on the fifth day, by one list and
	 * on the seventh by another, when the document has [timestamps].
	 */
	fun refusedWith(vararg timestamps: TimestampWrapper, valid: Set<String> = setOf("T-1")): Map<String, Set<String>> {
		val responder =
			certificate("C-responder", statement("R-7", revoked = 7), statement("R-5", revoked = 5))
		val signer = certificate("C-signer", statement("R-answer", responder))
		return dataOf(listOf(signer, responder), *timestamps)
			.withAnswersOfRevokedResponders(emptyMap()) { it.id in valid }
	}

	test("a valid timestamp from before the first revocation that covers the answer proves its age") {
		val authority = certificate("C-authority")

		refusedWith(timestamp("T-1", authority, 4, "R-7", "R-answer")) shouldBe emptyMap()
		refusedWith(timestamp("T-1", authority, 5, "R-answer")) shouldBe answerRefused
		refusedWith(timestamp("T-1", authority, 6, "R-answer")) shouldBe answerRefused
		refusedWith(timestamp("T-1", authority, 4, "R-7")) shouldBe answerRefused
		refusedWith(timestamp("T-1", authority, 4)) shouldBe answerRefused
		refusedWith(timestamp("T-1", authority, 4, "R-answer"), valid = emptySet()) shouldBe answerRefused
	}

	test("a timestamp proves nothing by the answer whose age it would prove, but by one that is proven") {
		val responder = certificate("C-responder", statement("R-list", revoked = 5))
		val first = certificate("C-first", statement("R-first", responder))
		val second = certificate("C-second", statement("R-second", responder))
		val signer = certificate("C-signer", statement("R-answer", responder))
		val certificates = listOf(signer, first, second, responder)

		/** What does not count when the timestamps are these. */
		fun refused(vararg timestamps: TimestampWrapper): Map<String, Set<String>> =
			dataOf(certificates, *timestamps).withAnswersOfRevokedResponders(emptyMap()) { true }

		val everyAnswer = mapOf(
			"C-signer" to setOf("R-answer"),
			"C-first" to setOf("R-first"),
			"C-second" to setOf("R-second"),
		)
		refused(
			timestamp("T-1", first, 2, "R-answer", "R-second"),
			timestamp("T-2", second, 3, "R-first"),
		) shouldBe everyAnswer
		refused(
			timestamp("T-1", first, 2, "R-answer"),
			timestamp("T-2", second, 3, "R-first"),
			timestamp("T-3", certificate("C-authority"), 4, "R-second"),
		) shouldBe emptyMap()
	}

	test("a timestamp is intact and trusted when its value, its signature and its authority are") {
		val lab = RevocationLab { tempdir() }
		val key = lab.newKey()
		val leaves = lab.use { List(4) { lab.certificate("Leaf $it", key = key).certificate } }

		/**
		 * A timestamp of an authority about which there is [statement], which has the four properties. When it is
		 * [trusted], the last two of the four certificates in its chain are. Of the one between them there is
		 * [statementAbove].
		 */
		fun timestamp(
			found: Boolean = true,
			intact: Boolean = true,
			signed: Boolean = true,
			trusted: Boolean = true,
			statement: CertificateRevocationWrapper = statement("R-list"),
			statementAbove: CertificateRevocationWrapper = statement("R-list"),
			readable: Boolean = true,
		): TimestampWrapper = mockk {
			val issuers = listOf(false, trusted, trusted).zip(leaves.drop(1)) { trusts, leaf ->
				certificate("C-above", statementAbove, trusted = trusts)
					.also { every { it.binaries } returns leaf.encoded.takeIf { readable } }
			}
			every { isMessageImprintDataFound } returns found
			every { isMessageImprintDataIntact } returns intact
			every { isSignatureValid } returns signed
			every { signingCertificate } returns certificate("C-authority", statement).also {
				every { it.binaries } returns leaves.first().encoded
				every { it.certificateChain } returns issuers
			}
		}

		val untilTrusted = leaves.take(3).map { DSSUtils.loadCertificate(it.encoded) }
		val authorities = mockk<TimestampAuthorityRule> { every { mayStateTime(untilTrusted) } returns true }
		val nobody = mockk<TimestampAuthorityRule> { every { mayStateTime(any()) } returns false }

		timestamp().isIntactAndTrusted(authorities) shouldBe true
		timestamp().isIntactAndTrusted(nobody) shouldBe false
		timestamp(found = false).isIntactAndTrusted(authorities) shouldBe false
		timestamp(intact = false).isIntactAndTrusted(authorities) shouldBe false
		timestamp(signed = false).isIntactAndTrusted(authorities) shouldBe false
		timestamp(trusted = false).isIntactAndTrusted(authorities) shouldBe false
		timestamp(statement = statement("R-list", revoked = 5)).isIntactAndTrusted(authorities) shouldBe false
		timestamp(statementAbove = statement("R-list", revoked = 5)).isIntactAndTrusted(authorities) shouldBe false
		timestamp(readable = false).isIntactAndTrusted(authorities) shouldBe false
		mockk<TimestampWrapper> { every { signingCertificate } returns null }
			.isIntactAndTrusted(authorities) shouldBe false
	}
})

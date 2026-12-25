package cz.pizavo.omnisign.data.repository

import eu.europa.esig.dss.diagnostic.CertificateRevocationWrapper
import eu.europa.esig.dss.diagnostic.CertificateWrapper
import eu.europa.esig.dss.diagnostic.DiagnosticData
import eu.europa.esig.dss.diagnostic.RevocationWrapper
import eu.europa.esig.dss.diagnostic.TimestampWrapper
import eu.europa.esig.dss.enumerations.RevocationReason
import eu.europa.esig.dss.enumerations.RevocationType
import eu.europa.esig.dss.spi.DSSUtils
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import java.util.Date
import kotlin.time.Duration.Companion.hours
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

	/**
	 * The timestamp [identifier] of [authority], which has [issuers], made on the day [made], that covers the answers
	 * [covered].
	 */
	fun timestamp(
		identifier: String,
		authority: CertificateWrapper,
		made: Int,
		vararg covered: String,
		issuers: List<CertificateWrapper> = emptyList(),
	): TimestampWrapper = mockk {
		every { id } returns identifier
		every { signingCertificate } returns authority
		every { certificateChain } returns issuers
		every { productionTime } returns day(made)
		every { timestampedRevocations } returns covered.map { answer ->
			mockk<RevocationWrapper> { every { id } returns answer }
		}
	}

	/** The diagnostic data of a document with these [certificates] and [timestamps]. */
	fun dataOf(certificates: List<CertificateWrapper>, vararg timestamps: TimestampWrapper): DiagnosticData = mockk {
		every { validationDate } returns day(20)
		every { usedCertificates } returns certificates
		every { timestampList } returns timestamps.toList()
		every { signatures } returns emptyList()
	}

	/** The newest of all data on [certificate]. */
	fun newestOn(certificate: CertificateWrapper): CertificateRevocationWrapper? =
		certificate.certificateRevocationData.maxByOrNull { it.productionDate }

	/** What counts of this data beside what was [refused] before, where DSS goes by what is [newest]. */
	fun DiagnosticData.counting(
		refused: Map<String, Set<String>> = emptyMap(),
		newest: (CertificateWrapper) -> CertificateRevocationWrapper? = ::newestOn,
		behind: (CertificateRevocationWrapper, CertificateWrapper) -> List<CertificateWrapper> =
			{ _, _ -> emptyList() },
		valid: (TimestampWrapper) -> Boolean = { true },
	): CountingEvidence = withAnswersOfRevokedResponders(refused, behind, newest, valid)

	/** What does not count of the one answer that a responder about which there are [statements] gave. */
	fun refusedOf(
		vararg statements: CertificateRevocationWrapper,
		trusted: Boolean = false,
		noCheck: Boolean = false,
		refused: Map<String, Set<String>> = emptyMap(),
	): Map<String, Set<String>> {
		val responder = certificate("C-responder", *statements, trusted = trusted, noCheck = noCheck)
		val signer = certificate("C-signer", statement("R-answer", responder))
		return dataOf(listOf(signer, responder)).counting(refused).refused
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
			return dataOf(listOf(signer) + chain.reversed()).counting().refused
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

			dataOf(listOf(first, second)).counting().refused shouldBe
				mapOf("C-first" to setOf("R-first"), "C-second" to setOf("R-second"))
		}

	/**
	 * What does not count when a responder that is not to be checked gave the answer about the signer by a renewed key
	 * for which there are the certificates [keys], and on the day [stamped] a timestamp covered the answer.
	 */
	fun refusedBy(
		vararg keys: CertificateWrapper,
		responder: CertificateWrapper = certificate("C-responder", noCheck = true),
		stamped: Int? = null,
		refused: Map<String, Set<String>> = emptyMap(),
	): Map<String, Set<String>> {
		val signer = certificate("C-signer", statement("R-answer", responder))
		val timestamps = listOfNotNull(stamped?.let { timestamp("T-1", certificate("C-authority"), it, "R-answer") })
		return dataOf(listOf(signer, responder) + keys, *timestamps.toTypedArray()).counting(
			refused,
			behind = { answer, certificate ->
				if (answer.id to certificate.id == "R-answer" to "C-signer") keys.toList() else emptyList()
			},
		).refused
	}

	/**
	 * A certificate of the renewed key that was revoked on the day [day], if on any, that is valid until the day
	 * [until], and that is not to be checked.
	 */
	fun key(day: Int?, until: Int = 30) =
		certificate("C-key-$day-$until", statement("R-key-$day", revoked = day), noCheck = true)
			.also { every { it.notAfter } returns day(until) }

	/** A certificate of the renewed key that is valid until the day [until], and of which nothing is said. */
	fun unknownKey(until: Int = 30) =
		certificate("C-unknown").also { every { it.notAfter } returns day(until) }

	test("an answer by a renewed key counts while one of the certificates of that key is good") {
		refusedBy(key(5)) shouldBe answerRefused
		refusedBy(key(null)) shouldBe emptyMap()
		refusedBy(unknownKey()) shouldBe emptyMap()
		refusedBy(key(5), key(7)) shouldBe answerRefused
		refusedBy(key(5), key(null)) shouldBe emptyMap()
		refusedBy(key(null), key(5)) shouldBe emptyMap()
		refusedBy(key(5), unknownKey()) shouldBe emptyMap()
	}

	test("a certificate of a renewed key that has expired vouches no more than a revoked one") {
		refusedBy(key(null, until = 19)) shouldBe answerRefused
		refusedBy(unknownKey(until = 19)) shouldBe answerRefused
		refusedBy(key(null, until = 20)) shouldBe emptyMap()
		refusedBy(key(5), key(null, until = 3)) shouldBe answerRefused
		refusedBy(key(null, until = 3), key(null)) shouldBe emptyMap()
		listOf(key(8, until = 6), key(6, until = 8)).forEach {
			refusedBy(it, stamped = 5) shouldBe emptyMap()
			refusedBy(it, stamped = 7) shouldBe answerRefused
		}
		refusedBy(key(5), key(null, until = 7), stamped = 6) shouldBe emptyMap()
		refusedBy(key(5), key(null, until = 7), stamped = 7) shouldBe answerRefused
	}

	test("what is refused about a renewed key does not revoke it") {
		val before = mapOf("C-key-5-30" to setOf("R-key-5"))

		refusedBy(key(5), refused = before) shouldBe before
	}

	test("a timestamp proves an answer older when neither the signer nor the key behind it was revoked by then") {
		refusedBy(key(5), stamped = 4) shouldBe emptyMap()
		refusedBy(key(5), stamped = 5) shouldBe answerRefused
		refusedBy(key(5), key(7), stamped = 6) shouldBe emptyMap()
		refusedBy(key(7), key(5), stamped = 7) shouldBe answerRefused
		listOf(5 to 7, 7 to 5).forEach { (ofSigner, ofKey) ->
			val responder = certificate("C-responder", statement("R-list", revoked = ofSigner))

			refusedBy(key(ofKey), responder = responder, stamped = 4) shouldBe emptyMap()
			refusedBy(key(ofKey), responder = responder, stamped = 6) shouldBe answerRefused
		}
	}

	test("a revocation list is no answer, and a refused answer is not refused twice") {
		val responder = certificate("C-responder", statement("R-list", revoked = 5))
		val list = statement("R-other-list").also { every { it.signingCertificate } returns responder }
		val signer = certificate("C-signer", list, statement("R-answer", responder))
		val refused = mapOf("C-signer" to setOf("R-answer"))

		dataOf(listOf(signer, responder)).counting(refused).refused shouldBeSameInstanceAs refused
	}

	/**
	 * What does not count of the answer that a responder gave which was revoked on the fifth day, by one list and
	 * on the seventh by another, when the document has [timestamps].
	 */
	fun refusedWith(vararg timestamps: TimestampWrapper, valid: Set<String> = setOf("T-1")): Map<String, Set<String>> {
		val responder =
			certificate("C-responder", statement("R-7", revoked = 7), statement("R-5", revoked = 5))
		val signer = certificate("C-signer", statement("R-answer", responder))
		return dataOf(listOf(signer, responder), *timestamps).counting { it.id in valid }.refused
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
			dataOf(certificates, *timestamps).counting().refused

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

	/** The timestamps that count when a responder revoked on the fifth day had answered about the signer too. */
	fun counting(
		authority: CertificateWrapper,
		vararg issuers: CertificateWrapper,
		newest: (CertificateWrapper) -> CertificateRevocationWrapper? = ::newestOn,
	): Set<String> {
		val responder = certificate("C-responder", statement("R-list", revoked = 5))
		val signer = certificate("C-signer", statement("R-answer", responder))
		val evidence = dataOf(
			listOf(signer, responder, authority) + issuers,
			timestamp("T-1", authority, 4, "R-answer", issuers = issuers.toList()),
		).counting(newest = newest)
		(evidence.refused["C-signer"] == null) shouldBe ("T-1" in evidence.timestamps)
		return evidence.timestamps
	}

	val revokedResponder = certificate("C-responder", statement("R-list", revoked = 5))
	val doubtful = statement("R-doubtful", revokedResponder, made = 3)

	test("a timestamp counts while newer data than a refused answer says that its authority is good") {
		counting(certificate("C-authority", doubtful)) shouldBe emptySet()
		counting(certificate("C-authority", doubtful, statement("R-newer", made = 4))) shouldBe setOf("T-1")
		counting(certificate("C-authority", statement("R-newer", made = 4), doubtful)) shouldBe setOf("T-1")
		counting(certificate("C-authority", doubtful, statement("R-older", made = 2))) shouldBe emptySet()
		counting(certificate("C-authority", doubtful, statement("R-newer", made = 4, revoked = 4))) shouldBe emptySet()
		counting(certificate("C-authority", doubtful, statement("R-newer", made = 4))) { null } shouldBe emptySet()
	}

	test("a refused answer about a certificate above the authority matters up to the trusted one") {
		val good = certificate("C-authority", statement("R-good"))
		val root = certificate("C-root", doubtful, trusted = true)
		val above = certificate("C-above", doubtful)

		counting(good, above, root) shouldBe emptySet()
		counting(good, certificate("C-above", doubtful, statement("R-newer", made = 4)), root) shouldBe setOf("T-1")
		counting(good, root) shouldBe setOf("T-1")
		counting(good, root, above) shouldBe setOf("T-1")
		counting(certificate("C-authority", doubtful, trusted = true), above) shouldBe setOf("T-1")
	}

	test("the timestamps that count are told also when no responder was revoked") {
		val authority = certificate("C-authority", statement("R-stranger", certificate("C-stranger")))
		val timestamps = arrayOf(
			timestamp("T-1", authority, 4),
			timestamp("T-2", certificate("C-other"), 4),
			timestamp("T-3", certificate("C-other"), 4),
		)
		val data = dataOf(listOf(authority), *timestamps)

		data.counting { it.id != "T-3" }.timestamps shouldBe setOf("T-1", "T-2")
		data.counting(mapOf("C-authority" to setOf("R-stranger"))).timestamps shouldBe setOf("T-2", "T-3")
	}

	test("the search ends once the time for the document is up") {
		val work = DocumentWork(DocumentWorkLimits(10.minutes), WorkClock(each = 1.hours))

		shouldThrow<DocumentTooCostlyError> { work.run { dataOf(emptyList()).counting() } }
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

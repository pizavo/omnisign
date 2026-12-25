package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.e2e.LocalTestTsa
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.validation.RevocationDataVerifier
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import java.util.Date
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies what an extension says of a document that holds an OCSP answer whose signer may not answer for the
 * certificate (see [OcspResponderRule]). To the document it is as if the answer were not there: newer data is
 * missing when it could not be downloaded, whatever the answer says, and nothing is missing once it was.
 */
class RefusedAnswerExtensionTest : FunSpec({

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	val ca = TrustedCertificateType.CA
	val root = lab.authority("Root")
	val otherRoot = lab.authority("Other root")
	val tsaRoot = lab.authority("TSA root")
	val stamper = lab.certificate("Stamper", tsaRoot, timeStamping = true)
	val stranger = lab.certificate("Responder", otherRoot, ocspSigning = true)
	val trusted = arrayOf(root to ca, otherRoot to ca, tsaRoot to TrustedCertificateType.ANY)

	/** The factory with DSS's own check of revocation data, which takes the answer of [stranger] too. */
	val credulous = spyk(lab.factory) {
		every { buildExtendCertificateVerifier(any(), any(), any()) } answers {
			callOriginal().also {
				it.verifier.revocationDataVerifier = RevocationDataVerifier.createDefaultRevocationDataVerifier()
			}
		}
	}

	/**
	 * A document at B-T and one of the certificates it rests on.
	 *
	 * @property subject The certificate.
	 * @property issuer The authority that issued it and publishes a revocation list.
	 * @property document The document, which holds no revocation data.
	 */
	class Case(val subject: TestPki.Leaf, val issuer: TestPki.Leaf, val document: ByteArray) {
		/** What [stranger] answers about the certificate. */
		val answer = lab.ocspResponse(subject, issuer, stranger)
	}

	/** The cases, by whose certificate it is. Each has an issuer of its own, whose list is taken down and put up. */
	val cases = buildMap {
		val signersIssuer = lab.authority("Signer's issuer", root)
		val signer = lab.certificate("Signer", signersIssuer)
		put("the signer", Case(signer, signersIssuer, lab.signed(signer, stamper, age = 2)))
		val stampersIssuer = lab.authority("Stamper's issuer", tsaRoot)
		val first = lab.certificate("First stamper", stampersIssuer, timeStamping = true)
		val another = lab.certificate("Another signer", root)
		put("the timestamp authority", Case(first, stampersIssuer, lab.signed(another, first, age = 2)))
	}

	/** The revocation lists of everybody in [case], [age] days old, the next ones promised for [until]. */
	fun lists(case: Case, age: Int, until: Date = lab.day(30)): List<ByteArray> =
		listOf(case.issuer, root, tsaRoot).map { lab.revocationList(it, age, until = until) }

	/**
	 * The parameters to extend [document] to [level], which give [judgedAs] instead when an extension reads its input
	 * for the last time.
	 */
	fun parameters(
		level: SignatureLevel,
		tsa: LocalTestTsa,
		document: ByteArray,
		judgedAs: ByteArray,
	): ArchivingParameters {
		val config = GlobalConfig(
			validation = ValidationConfig(useEuLotl = false),
			timestampServer = TimestampServerConfig(url = tsa.url),
		)
		return mockk {
			every { inputBytes } returnsMany List(7) { document } + judgedAs
			every { inputName } returns "document.pdf"
			every { targetLevel } returns level
			every { lostSignatures } returns emptySet()
			every { stopsForMissingData } returns false
			every { resolvedConfig } returns ResolvedConfig.resolve(config, null, null).shouldBeRight()
		}
	}

	/**
	 * What an extension of [document] to [level] gives with the verifiers of [services].
	 *
	 * @param judgedAs What the extension finds when it looks at the document as it was, to tell what is new.
	 */
	suspend fun extended(
		document: ByteArray,
		level: SignatureLevel,
		services: DssServiceFactory = lab.factory,
		judgedAs: ByteArray = document,
	): ArchivingResult = LocalTestTsa.start(stamper.p12, lab.password).use { tsa ->
		lab.archiving(*trusted, services = services)
			.extendDocument(parameters(level, tsa, document, judgedAs)).shouldBeRight()
	}

	/** The certificates this result says no revocation data could be retrieved for. */
	fun ArchivingResult.notRetrieved(): List<String> = annotatedWarnings
		.filter { "could not be retrieved" in it.summary.english() }.flatMap { it.affectedIds }

	/** Check that this result says that the revocation data of [leaf], and of nobody else, is missing. */
	fun ArchivingResult.shouldLackDataOf(leaf: TestPki.Leaf) {
		revocationDataMissing shouldBe true
		notRetrieved() shouldBe listOf(CertificateToken(leaf.certificate).dssIdAsString)
	}

	listOf(SignatureLevel.PADES_BASELINE_LT, SignatureLevel.PADES_BASELINE_LTA).forEach { level ->
		cases.forEach { (whose, case) ->
			val path = lab.listPath(case.issuer)

			test("an extension to ${level.name} finds the only answer about $whose to be no data")
				.config(timeout = 2.minutes, blockingTest = true) {
					val document = lab.withRevocationData(case.document, ocspResponses = listOf(case.answer))
					val list = lab.published.remove(path)
					val without = extended(document, level)
					lab.published[path] = list!!
					val with = extended(document, level)

					without.shouldLackDataOf(case.subject)
					with.achievedLevel shouldBe level
					with.revocationDataMissing shouldBe false
					with.annotatedWarnings.shouldBeEmpty()
				}

			test("an extension to ${level.name} says that old data of $whose was not refreshed, for all the answer")
				.config(timeout = 2.minutes, blockingTest = true) {
					val document = lab.withRevocationData(case.document, lists(case, age = 5), listOf(case.answer))
					val list = lab.published.remove(path)
					val result = extended(document, level)
					lab.published[path] = list!!

					result.shouldLackDataOf(case.subject)
				}
		}

		test("an extension to ${level.name} misses nothing beside a list issued after every use")
			.config(timeout = 2.minutes, blockingTest = true) {
				val issuer = lab.authority("Silent issuer", root)
				val signer = lab.certificate("Signer", issuer, ocspPath = "/ocsp/dead", listed = true)
				val case = Case(signer, issuer, lab.signed(signer, stamper, age = 2))
				val expired = lists(case, age = 1, until = lab.day(0))
				val document = lab.withRevocationData(case.document, expired, listOf(case.answer))
				lab.published.remove(lab.listPath(issuer))
				lab.requests.clear()

				val result = extended(document, level)

				result.achievedLevel shouldBe level
				result.revocationDataMissing shouldBe false
				result.annotatedWarnings.shouldBeEmpty()
				lab.requests shouldContain "/ocsp/dead"
				lab.requests shouldContain lab.listPath(issuer)
			}
	}

	test("an answer that got into the document all the same is no data for the signer")
		.config(timeout = 2.minutes, blockingTest = true) {
			val issuer = lab.authority("Misjudged issuer", root)
			val signer = lab.certificate("Misjudged", issuer, ocspPath = "/ocsp/misjudged")
			lab.published["/ocsp/misjudged"] = lab.ocspResponse(signer, issuer, stranger)
			val document = lab.signed(signer, age = 2)

			extended(document, SignatureLevel.PADES_BASELINE_LT, credulous).shouldLackDataOf(signer)
		}

	test("an answer the extension added refreshes nothing").config(timeout = 2.minutes, blockingTest = true) {
		val case = cases.getValue("the signer")
		val old = lists(case, age = 5)
		val before = lab.withRevocationData(case.document, old)
		val document = lab.withRevocationData(case.document, old, listOf(case.answer))
		val list = lab.published.remove(lab.listPath(case.issuer))
		val result = extended(document, SignatureLevel.PADES_BASELINE_LT, judgedAs = before)
		lab.published[lab.listPath(case.issuer)] = list!!

		result.shouldLackDataOf(case.subject)
	}
})

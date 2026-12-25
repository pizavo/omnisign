package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.CertificateSourceType
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.engine.spec.tempfile
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.spyk
import org.bouncycastle.asn1.x509.BasicConstraints
import java.util.Date
import kotlin.text.RegexOption.DOT_MATCHES_ALL
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies on real documents that [DssValidationRepository] lets an OCSP answer speak for a certificate only
 * when its signer may answer for it (see [OcspResponderRule]): for a signer's certificate, a timestamp
 * authority's and that of an intermediate authority. Every signature here is sound except for what the
 * revocation data says, and every answer says that the certificate is good.
 */
class OcspAnswerValidationTest : FunSpec({

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	val any = TrustedCertificateType.ANY
	val ca = TrustedCertificateType.CA
	val disregarded = LocalizableText.of(MessageKey.VALIDATION_OCSP_RESPONSE_DISREGARDED)
	val root = lab.authority("Root")
	val otherRoot = lab.authority("Other root")
	val issuing = lab.authority("Issuing CA", root)
	val tsaRoot = lab.authority("TSA root")
	val stamper = lab.certificate("Stamper", tsaRoot, timeStamping = true)
	val timeRoot = lab.authority("Time root")
	val trusted = arrayOf(root to ca, otherRoot to ca, tsaRoot to any, timeRoot to TrustedCertificateType.TSA)

	/**
	 * A certificate whose revocation status nothing but an embedded OCSP answer can tell.
	 *
	 * @property subject The certificate.
	 * @property issuer The authority that issued it.
	 * @property document A signature that rests on it.
	 */
	class Case(val subject: TestPki.Leaf, val issuer: TestPki.Leaf, val document: ByteArray)

	/** The cases, by whose certificate it is. */
	val cases = buildMap {
		val signer = lab.certificate("Signer", issuing, ocspPath = "/nobody")
		put("the signer's certificate", Case(signer, issuing, lab.signed(signer, stamper, age = 2)))
		val silentStamper = lab.certificate("Silent stamper", tsaRoot, timeStamping = true, ocspPath = "/nobody")
		val expired = lab.certificate("Expired signer", issuing, until = lab.day(-1))
		put("the timestamp's certificate", Case(silentStamper, tsaRoot, lab.signed(expired, silentStamper, age = 2)))
		val silentIssuing = lab.certificate(
			"Silent CA",
			root,
			BasicConstraints(true),
			lab.authorityUsage,
			ocspPath = "/nobody",
		)
		val below = lab.certificate("Signer below", silentIssuing)
		put("the issuing authority's certificate", Case(silentIssuing, root, lab.signed(below, stamper, age = 2)))
	}

	/** What the report says of the only signature of a document with [case]'s and the [answers] embedded. */
	suspend fun judged(
		case: Case,
		vararg answers: ByteArray,
		lists: List<ByteArray> = emptyList(),
		trust: Array<Pair<TestPki.Leaf, TrustedCertificateType>> = trusted,
		services: DssServiceFactory = lab.factory,
		policy: String? = null,
	): SignatureValidationResult = lab.validate(
		lab.withRevocationData(case.document, lists, answers.toList()),
		*trust,
		services = services,
		policy = policy,
	).signatures.single()

	/** Everything the report says of this signature and its timestamps in words. */
	fun SignatureValidationResult.messages(): List<LocalizableText> =
		errors + warnings + timestamps.flatMap { it.errors + it.warnings }

	/** Whether each OCSP answer about this signature's certificate was accepted. */
	fun SignatureValidationResult.answersAccepted(): List<Boolean?> =
		revocations.filter { it.method == "OCSP" }.map { it.accepted }

	/** The signers whose answer DSS may refuse by itself, so that leaving it out changes no verdict. */
	val doubtedByDss = setOf("a responder nobody trusts", "a responder the certificate issued")

	cases.forEach { (whose, case) ->
		val name = case.subject.certificate.subjectX500Principal.name.removePrefix("CN=")
		mapOf(
			"another certificate of the same issuer" to { lab.certificate("Colleague", case.issuer) },
			"a certificate of another trusted authority" to { lab.certificate("Stranger", otherRoot) },
			"the responder of another trusted authority" to { lab.certificate("Other", otherRoot, ocspSigning = true) },
			"the certificate itself" to { case.subject },
			"a second certificate for the same key" to
				{ lab.certificate(name, case.issuer, ocspSigning = true, key = lab.keyOf(case.subject)) },
			"a responder the certificate issued" to { lab.certificate("Own", case.subject, ocspSigning = true) },
			"a responder nobody trusts" to { lab.certificate("Nobody", ocspSigning = true) },
		).forEach { (who, answerer) ->
			test("$who cannot answer for $whose").config(timeout = 2.minutes, blockingTest = true) {
				val answer = lab.ocspResponse(case.subject, case.issuer, answerer())

				val signature = judged(case, answer)

				signature.indication shouldBe ValidationIndication.INDETERMINATE
				if (who !in doubtedByDss) signature.errors.first() shouldBe disregarded
				signature.messages() shouldContain disregarded
				signature.answersAccepted().filter { it != false } shouldBe emptyList()
				signature.answersAccepted().size shouldBe if (whose == "the signer's certificate") 1 else 0
			}
		}

		val top = if (case.issuer === tsaRoot) tsaRoot else root
		mapOf(
			"a person with a certificate of version 1" to lab.versionOne("Old person", case.issuer),
			"an authority trusted for timestamps only" to timeRoot,
			"another authority of the same root" to lab.authority("Sibling CA", top),
		).forEach { (who, outsider) ->
			test("a responder of $who cannot answer for $whose, whatever copies it comes with")
				.config(timeout = 2.minutes, blockingTest = true) {
					val responder = lab.certificate("Responder", outsider, ocspSigning = true)
					val copies = lab.copiesBy(outsider, *setOf(case.issuer, top).toTypedArray())

					listOf(copies.take(1), copies.takeLast(1), copies).distinct().forEach { some ->
						val alongside = some + outsider
						val answer = lab.ocspResponse(case.subject, case.issuer, responder, alongside = alongside)

						val signature = judged(case, answer)

						signature.indication shouldBe ValidationIndication.INDETERMINATE
						signature.messages() shouldContain disregarded
						signature.answersAccepted().filter { it != false } shouldBe emptyList()
					}
				}
		}

		val issuer = case.issuer.certificate.subjectX500Principal.name.removePrefix("CN=")
		val above = if (case.issuer === issuing) root else case.issuer
		val renewed = lab.authority(issuer, above)
		val local = lab.certificate("Local responder", ocspSigning = true)
		mapOf<String, Pair<TestPki.Leaf, List<TestPki.Leaf>>>(
			"the issuer itself" to (case.issuer to emptyList()),
			"a responder of the issuer" to (lab.certificate("Own", case.issuer, ocspSigning = true) to emptyList()),
			"a responder of the root" to (lab.certificate("Upper", above, ocspSigning = true) to emptyList()),
			"the issuer with its renewed key" to (renewed to emptyList()),
			"a responder of the issuer's renewed key" to
				(lab.certificate("New", renewed, ocspSigning = true) to listOf(renewed)),
			"a responder the user trusts" to (local to emptyList()),
		).forEach { (who, answerer) ->
			test("$who can answer for $whose").config(timeout = 2.minutes, blockingTest = true) {
				val (responder, alongside) = answerer
				val answer = lab.ocspResponse(case.subject, case.issuer, responder, alongside = alongside)

				val signature = judged(case, answer, trust = trusted + (local to any))

				signature.indication shouldBe ValidationIndication.TOTAL_PASSED
				signature.messages() shouldNotContain disregarded
				signature.answersAccepted().filter { it != true } shouldBe emptyList()
			}
		}

		test("without an answer nothing tells whether $whose was revoked") {
			val signature = judged(case)

			signature.indication shouldBe ValidationIndication.INDETERMINATE
			signature.messages() shouldNotContain disregarded
		}
	}

	val signersCase = cases.getValue("the signer's certificate")

	test("a responder a trusted list names can answer") {
		val listed = lab.certificate("Listed responder")
		val list = object : CommonTrustedCertificateSource() {
			override fun getCertificateSourceType(): CertificateSourceType = CertificateSourceType.TRUSTED_LIST
		}.apply { addCertificate(DSSUtils.loadCertificate(listed.certificate.encoded)) }
		val withList = spyk(lab.factory) {
			every { buildValidationCertificateVerifier(any(), any(), any()) } answers {
				callOriginal().also { it.verifier.addTrustedCertSources(list) }
			}
		}
		val answer = lab.ocspResponse(signersCase.subject, issuing, listed)

		judged(signersCase, answer, services = withList).indication shouldBe ValidationIndication.TOTAL_PASSED
		judged(signersCase, answer).messages() shouldContain disregarded
	}

	test("an answer dated before a trusted list began to trust the issuer counts no more than any other")
		.config(timeout = 2.minutes, blockingTest = true) {
			val list = object : CommonTrustedCertificateSource() {
				override fun getCertificateSourceType(): CertificateSourceType = CertificateSourceType.TRUSTED_LIST

				override fun isTrustedAtTime(certificateToken: CertificateToken, controlTime: Date): Boolean =
					isTrusted(certificateToken) && controlTime.after(lab.day(-10))
			}.apply { addCertificate(DSSUtils.loadCertificate(issuing.certificate.encoded)) }
			val withList = spyk(lab.factory) {
				every { buildValidationCertificateVerifier(any(), any(), any()) } answers {
					callOriginal().also { it.verifier.addTrustedCertSources(list) }
				}
			}
			val revoked = lab.certificate("Revoked signer", issuing)
			lab.published[lab.listPath(issuing)] = lab.revocationList(issuing, 0, revoked to lab.day(-5))
			val copy = lab.copiesBy(timeRoot, issuing).single()
			val responder = lab.certificate("Responder", timeRoot, ocspSigning = true)
			val trust = arrayOf(tsaRoot to any, timeRoot to TrustedCertificateType.TSA)

			listOf(revoked, lab.under(copy, revoked)).forEach { signer ->
				listOf(0, -20).forEach { made ->
					val answer =
						lab.ocspResponse(signer, issuing, responder, alongside = listOf(copy), made = lab.day(made))
					val case = Case(signer, issuing, lab.signed(signer, stamper, age = 2))
					lab.requests.clear()

					val signature = judged(case, answer, trust = trust, services = withList)

					signature.indication shouldBe ValidationIndication.INDETERMINATE
					signature.messages() shouldContain disregarded
					signature.revocations.filter { it.revoked }.map { it.method } shouldBe listOf("CRL")
					lab.requests shouldContain lab.listPath(issuing)
				}
			}
		}

	test("a responder of the root can answer when the issuing authority is trusted too") {
		val answer = lab.ocspResponse(signersCase.subject, issuing, lab.certificate("Upper", root, ocspSigning = true))

		listOf(any, ca).forEach { type ->
			val signature = judged(signersCase, answer, trust = trusted + (issuing to type))

			signature.indication shouldBe ValidationIndication.TOTAL_PASSED
			signature.messages() shouldNotContain disregarded
		}
	}

	test("an authority between the issuer and the root has responders once it is trusted") {
		val upper = lab.authority("Upper CA", root)
		val middle = lab.authority("Middle CA", upper)
		val signer = lab.certificate("Signer", middle, ocspPath = "/nobody")
		val case = Case(signer, middle, lab.signed(signer, stamper, age = 2))
		val answer = lab.ocspResponse(signer, middle, lab.certificate("Responder", upper, ocspSigning = true))

		judged(case, answer).messages() shouldContain disregarded
		judged(case, answer).indication shouldBe ValidationIndication.INDETERMINATE
		judged(case, answer, trust = trusted + (upper to ca)).indication shouldBe ValidationIndication.TOTAL_PASSED
	}

	test("the root of a timestamp authority has responders though it is trusted for timestamps only") {
		val timeIssuing = lab.authority("Time CA", timeRoot)
		val timer = lab.certificate("Timer", timeIssuing, timeStamping = true, ocspPath = "/nobody")
		val expired = lab.certificate("Expired signer", issuing, until = lab.day(-1))
		val case = Case(timer, timeIssuing, lab.signed(expired, timer, age = 2))
		val responder = lab.certificate("Responder", timeRoot, ocspSigning = true)

		val signature = judged(case, lab.ocspResponse(timer, timeIssuing, responder))

		signature.indication shouldBe ValidationIndication.TOTAL_PASSED
		signature.messages() shouldNotContain disregarded
	}

	test("a signature that only an authority trusted for timestamps stands behind makes no document valid") {
		val signer = lab.under(lab.copiesBy(timeRoot, issuing).single(), signersCase.subject)
		val responder = lab.certificate("Responder", timeRoot, ocspSigning = true)
		val answer = lab.ocspResponse(signer, issuing, responder)
		val signed = lab.signed(signer, stamper, age = 2)

		val report = lab.validate(lab.withRevocationData(signed, ocspResponses = listOf(answer)), *trusted)

		report.overallResult shouldBe ValidationResult.INDETERMINATE
		report.signatures.single().policyUntrusted shouldBe true
	}

	test("a responder can answer when only the trust settings know an authority between it and the certificate") {
		val upper = lab.authority("Upper CA", root)
		val middle = lab.withoutIssuers(lab.authority("Middle CA", upper))
		val signer = lab.certificate("Signer", middle, ocspPath = "/nobody")
		val answer = lab.ocspResponse(signer, middle, lab.certificate("Responder", root, ocspSigning = true))
		val document = lab.withRevocationData(lab.signed(signer, stamper, age = 2), ocspResponses = listOf(answer))

		val linked = lab.validate(document, *trusted, middle to ca, upper to ca).signatures.single()
		val unlinked = lab.validate(document, *trusted, middle to ca).signatures.single()

		linked.indication shouldBe ValidationIndication.TOTAL_PASSED
		linked.messages() shouldNotContain disregarded
		unlinked.messages() shouldContain disregarded
	}

	test("an answer without a certificate counts from the issuer, which is known, and from no unknown signer") {
		val honest = lab.ocspResponse(signersCase.subject, issuing, issuing, bare = true)
		val responder = lab.certificate("Own", issuing, ocspSigning = true)
		val unknown = lab.ocspResponse(signersCase.subject, issuing, responder, bare = true)

		judged(signersCase, honest).indication shouldBe ValidationIndication.TOTAL_PASSED
		val signature = judged(signersCase, unknown)
		signature.indication shouldBe ValidationIndication.INDETERMINATE
		signature.messages() shouldContain disregarded
	}

	test("under a policy that asks for no trusted responder, an answer nobody may give still counts for nothing") {
		val lenient = tempfile(suffix = ".xml").apply {
			val policy = OcspAnswerValidationTest::class.java.getResource("/policy/constraint.xml")!!.readText()
			val revocation = Regex("(<Revocation>.*?<ProspectiveCertificateChain Level=\")FAIL", DOT_MATCHES_ALL)
			writeText(policy.replace(revocation, "$1WARN"))
		}.path
		val nobody = lab.ocspResponse(signersCase.subject, issuing, lab.certificate("Nobody", ocspSigning = true))
		val honest = lab.ocspResponse(signersCase.subject, issuing, issuing)

		val signature = judged(signersCase, nobody, policy = lenient)

		signature.indication shouldBe ValidationIndication.INDETERMINATE
		signature.errors.first() shouldBe disregarded
		signature.answersAccepted() shouldBe listOf(false)
		judged(signersCase, honest, policy = lenient).indication shouldBe ValidationIndication.TOTAL_PASSED
	}

	test("a signature nobody trusts gets no word about an honest answer") {
		val responder = lab.certificate("Own", issuing, ocspSigning = true)

		val signature = judged(
			signersCase,
			lab.ocspResponse(signersCase.subject, issuing, responder),
			trust = arrayOf(tsaRoot to any),
		)

		signature.indication shouldBe ValidationIndication.INDETERMINATE
		signature.messages() shouldNotContain disregarded
	}

	test("a signature that is sound by other data keeps its verdict and warns of the answer that does not count") {
		val document = lab.signed(lab.certificate("Listed signer", root), stamper, age = 2)
		val sound = Case(lab.certificate("Unused", issuing), issuing, document)
		val silentSigner = signersCase.subject
		val two = lab.signed(silentSigner, stamper, age = 1, document = document)
		val forged = lab.ocspResponse(silentSigner, issuing, lab.certificate("Colleague", issuing))

		val signatures = lab.validate(lab.withRevocationData(two, ocspResponses = listOf(forged)), *trusted).signatures

		judged(sound).indication shouldBe ValidationIndication.TOTAL_PASSED
		withClue(signatures) {
			signatures.map { it.indication }.toSet() shouldBe
				setOf(ValidationIndication.TOTAL_PASSED, ValidationIndication.INDETERMINATE)
			signatures.filter { it.messages().contains(disregarded) }.map { it.indication } shouldBe
				listOf(ValidationIndication.INDETERMINATE)
		}
	}

	test("a revocation list that the issuer did not sign counts for nothing") {
		val colleague = lab.certificate("Colleague", issuing)
		val inItsName = lab.revocationList(TestPki.Leaf(issuing.certificate, colleague.privateKey, issuing.p12))
		val inOwnName = lab.revocationList(colleague)
		val honest = lab.revocationList(issuing)

		listOf(inItsName, inOwnName).forEach { list ->
			judged(signersCase, lists = listOf(list)).indication shouldBe ValidationIndication.INDETERMINATE
		}
		judged(signersCase, lists = listOf(honest)).indication shouldBe ValidationIndication.TOTAL_PASSED
	}
})

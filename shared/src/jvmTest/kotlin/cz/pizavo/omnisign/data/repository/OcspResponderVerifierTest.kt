package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.X500PrincipalHelper
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.validation.RevocationDataVerifier
import eu.europa.esig.dss.spi.validation.ValidationContext
import eu.europa.esig.dss.spi.x509.CommonCertificateSource
import eu.europa.esig.dss.spi.x509.ListCertificateSource
import eu.europa.esig.dss.spi.x509.revocation.crl.ExternalResourcesCRLSource
import eu.europa.esig.dss.spi.x509.revocation.ocsp.OCSPToken
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import io.mockk.verifyOrder
import org.bouncycastle.cert.ocsp.BasicOCSPResp
import org.bouncycastle.cert.ocsp.OCSPResp
import java.lang.reflect.Modifier
import java.util.Date

/**
 * Verifies which OCSP answers [OcspResponderVerifier] lets DSS rely on while it gathers revocation data, and
 * that it leaves everything else as DSS has it by default. Who may answer is decided by [OcspResponderRule],
 * which has its own spec and says here what a test wants.
 */
class OcspResponderVerifierTest : FunSpec({

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	val issuing = lab.authority("Issuing CA")
	val signer = lab.certificate("Signer", issuing)
	val responder = lab.certificate("Responder", issuing, ocspSigning = true)

	/** The certificate of [leaf] as DSS holds it. */
	fun token(leaf: TestPki.Leaf): CertificateToken = DSSUtils.loadCertificate(leaf.certificate.encoded)

	/** What DSS reads from the [bytes] of an OCSP answer about [subject]. */
	fun read(bytes: ByteArray, subject: TestPki.Leaf = signer): OCSPToken {
		val response = OCSPResp(bytes).responseObject as BasicOCSPResp
		return OCSPToken(response, response.responses.single(), token(subject), token(issuing))
	}

	/** A rule that says that [allowed] signers may answer, and otherwise is the real one. */
	fun rule(vararg allowed: TestPki.Leaf): OcspResponderRule = spyk(OcspResponderRule(emptyList()) { emptyList() }) {
		val signers = allowed.map { token(it) }
		every { mayAnswer(any(), any(), any()) } answers { firstArg<CertificateToken>() in signers }
	}

	/** A source of certificates that holds those of [leaves]. */
	fun sourceOf(vararg leaves: TestPki.Leaf): ListCertificateSource =
		ListCertificateSource(CommonCertificateSource().apply { leaves.forEach { addCertificate(token(it)) } })

	/** A validation that has processed the certificates of [processed], and found [unused] besides. */
	fun validation(
		vararg processed: TestPki.Leaf,
		unused: ListCertificateSource = ListCertificateSource(),
	): ValidationContext = mockk(relaxed = true) {
		every { allCertificateSources } returns unused
		every { processedCertificates } returns processed.map { token(it) }.toSet()
	}

	/** The verifier under [rule] in the [validation], where the certificates of [trusted] are trusted. */
	fun verifierWith(
		rule: OcspResponderRule,
		validation: ValidationContext? = null,
		vararg trusted: TestPki.Leaf,
	): OcspResponderVerifier {
		val source = sourceOf(*trusted)
		return OcspResponderVerifier(rule) { source }.apply { validation?.let { setValidationContext(it) } }
	}

	val answer = lab.ocspResponse(signer, issuing, responder)
	val bareAnswer = lab.ocspResponse(signer, issuing, responder, bare = true)

	/** Whether DSS may rely on [token] in each of the ways it asks. */
	fun OcspResponderVerifier.relyOn(
		token: OCSPToken,
		issuer: CertificateToken? = token.issuerCertificateToken,
	): List<Boolean> = listOf(
		isAcceptable(token, issuer, listOfNotNull(issuer, token(issuing)), Date()),
		isAcceptable(token, issuer, Date()),
		isAcceptable(token, issuer),
	)

	test("an answer counts exactly when its signer may answer for the certificate") {
		val token = read(answer)

		verifierWith(rule(responder), validation(issuing)).relyOn(token).toSet() shouldBe setOf(true)
		verifierWith(rule(issuing), validation(issuing)).relyOn(token).toSet() shouldBe setOf(false)
	}

	test("it knows an answer as genuine that its signer may give, even one that cannot count for the certificate") {
		val expired = lab.certificate("Expired signer", issuing, until = lab.day(-1))
		val late = read(lab.ocspResponse(expired, issuing, responder), expired)

		/** Whether [token] counts and whether it is genuine, once DSS has judged it, where [vouched] may answer. */
		fun judged(token: OCSPToken, vouched: TestPki.Leaf): Pair<Boolean, Boolean> {
			val verifier = verifierWith(rule(vouched), validation(issuing))
			verifier.isGenuine(token) shouldBe false
			return verifier.isAcceptable(token, token.issuerCertificateToken, Date()) to verifier.isGenuine(token)
		}

		judged(read(answer), responder) shouldBe (true to true)
		judged(read(answer), issuing) shouldBe (false to false)
		judged(late, responder) shouldBe (false to true)
	}

	test("an answer that DSS itself refuses stays refused") {
		val late = lab.certificate("Late responder", issuing, ocspSigning = true, until = lab.day(-1))

		verifierWith(rule(late), validation(issuing))
			.relyOn(read(lab.ocspResponse(signer, issuing, late))).toSet() shouldBe setOf(false)
	}

	test("an answer that does not count is not fresh, one that counts is while DSS takes it for fresh") {
		val token = read(answer)

		listOf(Context.SIGNATURE, Context.TIMESTAMP, Context.REVOCATION).forEach { context ->
			verifierWith(rule(responder)).isRevocationDataFresh(token, lab.day(-1), context) shouldBe true
			verifierWith(rule(responder)).isRevocationDataFresh(token, lab.day(1), context) shouldBe false
			verifierWith(rule(issuing)).isRevocationDataFresh(token, lab.day(-1), context) shouldBe false
		}
	}

	test("an answer without its signer's certificate counts once DSS has processed the certificate") {
		val token = read(bareAnswer)
		val verifier = verifierWith(rule(responder))
		token.issuerCertificateToken.shouldBeNull()

		verifier.isRevocationDataFresh(token, lab.day(-1), Context.SIGNATURE) shouldBe false
		token.isSignedBy(token(responder)) shouldBe true
		verifier.setValidationContext(validation(responder, issuing))

		verifier.relyOn(token, token(responder)).toSet() shouldBe setOf(true)
		verifier.isRevocationDataFresh(token, lab.day(-1), Context.SIGNATURE) shouldBe true
		listOf(
			verifierWith(rule(issuing), validation(responder, issuing)),
			verifierWith(rule(responder), validation(issuing, unused = sourceOf(responder))),
		).forEach { it.isRevocationDataFresh(token, lab.day(-1), Context.SIGNATURE) shouldBe false }
	}

	test("a revocation list is left to DSS") {
		val list = InMemoryDocument(lab.revocationList(issuing))
		val token = ExternalResourcesCRLSource(list).getRevocationToken(token(signer), token(issuing))
		val verifier = verifierWith(rule())

		verifier.isAcceptable(token, token(issuing), listOf(token(issuing)), Date()) shouldBe true
		verifier.isRevocationDataFresh(token, lab.day(-1), Context.SIGNATURE) shouldBe true
	}

	test("the issuer of the signer is looked for only when it is not known") {
		val token = read(answer)
		val unknown = validation(unused = sourceOf(issuing))
		val processed = validation(issuing)
		val withTrusted = validation()

		verifierWith(rule(responder), unknown).isAcceptable(token, Date())
		verifierWith(rule(responder), processed).isAcceptable(token, Date())
		verifierWith(rule(responder), withTrusted, issuing).isAcceptable(token, Date())

		verify(exactly = 1) { unknown.getRevocationData(token(responder)) }
		verifyOrder {
			unknown.addCertificateTokenForVerification(token(responder))
			unknown.getRevocationData(token(responder))
		}
		listOf(processed, withTrusted).forEach { known ->
			verify(exactly = 0) { known.addCertificateTokenForVerification(any()) }
			verify(exactly = 0) { known.getRevocationData(any()) }
		}
	}

	test("the issuer of the signer that comes with the answer is given to DSS, and nothing else in the answer is") {
		val others = lab.copiesBy(issuing, issuing) + lab.authority("Alongside")
		val token = read(lab.ocspResponse(signer, issuing, responder, alongside = others + issuing))
		val validation = validation()

		verifierWith(rule(responder), validation).isAcceptable(token, Date())

		verifyOrder {
			validation.addCertificateTokenForVerification(token(responder))
			validation.addCertificateTokenForVerification(any())
			validation.getRevocationData(token(responder))
		}
		verify(exactly = 2) { validation.addCertificateTokenForVerification(any()) }
		verify(exactly = 0) { validation.addCertificateTokenForVerification(token(others.last())) }
	}

	test("a signer that needs revocation data itself counts once the validation holds some for it") {
		val asking = lab.certificate("Asking responder", issuing, ocspSigning = true, noCheck = false)
		val token = read(lab.ocspResponse(signer, issuing, asking))
		val list = ExternalResourcesCRLSource(InMemoryDocument(lab.revocationList(issuing)))
		val without = validation(issuing)
		val with = validation(issuing)
		every { without.getRevocationData(token(asking)) } returns emptyList()
		every { with.getRevocationData(token(asking)) } returns
			listOf(list.getRevocationToken(token(asking), token(issuing)))

		verifierWith(rule(asking), without).relyOn(token).toSet() shouldBe setOf(false)
		verifierWith(rule(asking), with).relyOn(token).toSet() shouldBe setOf(true)
	}

	test("the rule gets what DSS has processed and what is trusted, and nothing that merely lies about") {
		val alongside = lab.authority("Alongside")
		val inDocument = lab.authority("In the document")
		val processed = lab.authority("Processed")
		val trusted = lab.authority("Trusted")
		val token = read(lab.ocspResponse(signer, issuing, responder, alongside = listOf(alongside)))
		val answerer = token(responder)
		val known = slot<(X500PrincipalHelper) -> Collection<CertificateToken>>()
		val rule = rule()
		every { rule.mayAnswer(token(responder), token(signer), capture(known)) } returns true
		val validation = validation(processed, issuing, unused = sourceOf(inDocument))

		verifierWith(rule, validation, trusted)
			.isAcceptable(token, answerer, listOf(answerer, token(alongside)), Date()) shouldBe true

		listOf(processed to 1, trusted to 1, responder to 1, issuing to 1, alongside to 0, inDocument to 0)
			.forEach { (leaf, times) ->
				withClue(leaf.certificate.subjectX500Principal) {
					known.captured(token(leaf).subject).count { it == token(leaf) } shouldBe times
				}
			}
	}

	test("every setting is the one DSS has by default") {
		val settings = RevocationDataVerifier::class.java.declaredFields
			.filterNot { Modifier.isStatic(it.modifiers) }.onEach { it.isAccessible = true }
		val default = RevocationDataVerifier.createDefaultRevocationDataVerifier()

		settings.shouldNotBeEmpty()
		settings.associate { it.name to it.get(verifierWith(rule())) } shouldBe
			settings.associate { it.name to it.get(default) }
	}
})

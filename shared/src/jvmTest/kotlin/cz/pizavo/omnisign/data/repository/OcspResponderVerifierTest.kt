package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.CertificateStatus
import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.RevocationReason
import eu.europa.esig.dss.enumerations.RevocationType
import eu.europa.esig.dss.enumerations.TimestampedObjectType
import eu.europa.esig.dss.model.InMemoryDocument
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.X500PrincipalHelper
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.exception.DSSExternalResourceException
import eu.europa.esig.dss.spi.validation.CertificateVerifier
import eu.europa.esig.dss.spi.validation.RevocationDataVerifier
import eu.europa.esig.dss.spi.validation.TrustAnchorVerifier
import eu.europa.esig.dss.spi.validation.ValidationContext
import eu.europa.esig.dss.spi.x509.CommonCertificateSource
import eu.europa.esig.dss.spi.x509.ListCertificateSource
import eu.europa.esig.dss.spi.x509.revocation.RevocationToken
import eu.europa.esig.dss.spi.x509.revocation.crl.CRLToken
import eu.europa.esig.dss.spi.x509.revocation.crl.ExternalResourcesCRLSource
import eu.europa.esig.dss.spi.x509.revocation.ocsp.OCSPToken
import eu.europa.esig.dss.spi.x509.tsp.TimestampToken
import eu.europa.esig.dss.spi.x509.tsp.TimestampedReference
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.spyk
import io.mockk.verify
import io.mockk.verifyOrder
import org.bouncycastle.asn1.x509.BasicConstraints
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

	/**
	 * The verifier under [rule] in the [validation], where the certificates of [trusted] are trusted as [type]. The
	 * validation is that of [online], if there is one.
	 */
	fun verifierWith(
		rule: OcspResponderRule,
		validation: ValidationContext? = null,
		vararg trusted: TestPki.Leaf,
		online: CertificateVerifier? = null,
		type: TrustedCertificateType = TrustedCertificateType.ANY,
	): OcspResponderVerifier {
		val source = sourceOf(*trusted)
		val authorities = TimestampAuthorityRule(trusted.map { token(it) to type }) { false }
		return OcspResponderVerifier(rule, authorities, online) { source }.apply {
			validation?.let { setValidationContext(it) }
			online?.let { setTrustAnchorVerifier(it.trustAnchorVerifier) }
		}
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

	test("it knows whom a responder has answered for, also through others and when no answer counts") {
		val other = lab.certificate("Other responder", issuing, ocspSigning = true)
		val verifier = verifierWith(rule(), validation(issuing))
		val (id, otherId) = listOf(responder, other).map { token(it).dssIdAsString }

		verifier.answeredFor(id).shouldBeEmpty()
		listOf(signer to responder, responder to responder, responder to other).forEach { (subject, by) ->
			verifier.isAcceptable(read(lab.ocspResponse(subject, issuing, by), subject), Date()) shouldBe false
		}

		listOf(id, otherId).forEach { verifier.answeredFor(it) shouldBe setOf(id, token(signer).dssIdAsString) }
		verifier.answeredFor(token(signer).dssIdAsString).shouldBeEmpty()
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
		verifyOrder {
			with.addCertificateTokenForVerification(token(asking))
			with.getRevocationData(token(asking))
		}
	}

	context("the certificate of the signer was revoked") {
		val asking = lab.certificate("Asking responder", issuing, ocspSigning = true, noCheck = false)
		val token = read(lab.ocspResponse(signer, issuing, asking))
		val tsaRoot = lab.authority("TSA root")
		val tsa = lab.authority("TSA", tsaRoot)
		val stamper = lab.certificate("Stamper", tsa, timeStamping = true)
		val stranger = lab.certificate("Stranger", timeStamping = true)

		/**
		 * What the issuer's list, or an answer of [answerer], says of the signer on the day [made]: that it was
		 * revoked on the day [revoked], or without one that it is good.
		 */
		fun statement(
			revoked: Int? = null,
			made: Int = -1,
			why: RevocationReason = RevocationReason.KEY_COMPROMISE,
			valid: Boolean = true,
			what: CertificateStatus = if (revoked == null) CertificateStatus.GOOD else CertificateStatus.REVOKED,
			answerer: TestPki.Leaf? = null,
			inDocument: Boolean = true,
		): RevocationToken<*> = mockk<OCSPToken> {
			every { isInternal } returns inDocument
			every { isValid } returns valid
			every { status } returns what
			every { reason } returns why.takeIf { revoked != null }
			every { revocationDate } returns revoked?.let { lab.day(it) }
			every { productionDate } returns lab.day(made)
			every { revocationType } returns if (answerer == null) RevocationType.CRL else RevocationType.OCSP
			every { relatedCertificate } returns token(asking)
			every { issuerCertificateToken } returns answerer?.let { token(it) }
			every { publicKeyOfTheSigner } returns null
		}

		/** The timestamp [identifier] of [authority] from the day [made] that covers the answer [covered]. */
		fun timestamp(
			made: Int = -6,
			valid: Boolean = true,
			authority: TestPki.Leaf? = stamper,
			covered: String = token.dssIdAsString,
			identifier: String = "T-1",
		): TimestampToken = mockk {
			every { dssIdAsString } returns identifier
			every { generationTime } returns lab.day(made)
			every { isValid } returns valid
			every { creationDate } returns lab.day(made)
			every { issuerX500Principal } returns null
			every { isSignedBy(any<CertificateToken>()) } answers {
				firstArg<CertificateToken>() == authority?.let { token(it) }
			}
			every { timestampedReferences } returns listOf(
				TimestampedReference("C-1", TimestampedObjectType.CERTIFICATE),
				TimestampedReference(covered, TimestampedObjectType.REVOCATION),
			)
		}

		/**
		 * A validation that knows these [statements] and [timestamps], and that the certificate of [revokedStamper]
		 * was revoked, or what [ofStamper] says of it.
		 */
		fun knowing(
			statements: List<RevocationToken<*>>,
			vararg timestamps: TimestampToken,
			revokedStamper: TestPki.Leaf? = null,
			ofStamper: List<RevocationToken<*>> = listOf(statement(revoked = -1)),
		): ValidationContext = validation(issuing, stranger, stamper, tsa, tsaRoot).also { validation ->
			every { validation.getRevocationData(token(asking)) } returns statements
			every { validation.processedTimestamps } returns timestamps.toSet()
			revokedStamper?.let { owner ->
				every { validation.getRevocationData(token(owner)) } returns ofStamper
			}
		}

		/** Whether DSS may take the answer for fresh. */
		fun OcspResponderVerifier.takeTheAnswer(): Boolean =
			isRevocationDataFresh(token, lab.day(-1), Context.SIGNATURE)

		/** Whether DSS may take the answer for fresh when it knows these [statements] and [timestamps]. */
		fun taken(
			statements: List<RevocationToken<*>>,
			vararg timestamps: TimestampToken,
			type: TrustedCertificateType = TrustedCertificateType.ANY,
			revokedStamper: TestPki.Leaf? = null,
		): Boolean {
			val validation = knowing(statements, *timestamps, revokedStamper = revokedStamper)
			return verifierWith(rule(asking, responder), validation, tsaRoot, type = type).takeTheAnswer()
		}

		val revoked = listOf(statement(revoked = -5))

		test("its answer counts for nothing, also where DSS asks about a day before that, unless it is proven older") {
			val list = ExternalResourcesCRLSource(
				InMemoryDocument(lab.revocationList(issuing, 0, asking to lab.day(-5))),
			).getRevocationToken(token(asking), token(issuing))
			val validation = validation(issuing)
			every { validation.getRevocationData(token(asking)) } returns listOf(list)
			every { validation.processedCertificates } returns setOf(token(issuing), token(tsa), token(stamper))
			val answerer = token.issuerCertificateToken

			listOf(emptySet<TimestampToken>() to false, setOf(timestamp()) to true).forEach { (timestamps, counts) ->
				every { validation.processedTimestamps } returns timestamps
				verifierWith(rule(asking), validation, tsaRoot)
					.isAcceptable(token, answerer, listOf(answerer, token(issuing)), lab.day(-7)) shouldBe counts
			}
		}

		test("what is not known, not valid or not for its signer to say does not revoke it") {
			val hold = RevocationReason.CERTIFICATE_HOLD

			taken(emptyList()) shouldBe true
			taken(listOf(statement())) shouldBe true
			taken(revoked) shouldBe false
			taken(listOf(statement(), statement(revoked = -5))) shouldBe false
			taken(listOf(statement(revoked = -5, valid = false))) shouldBe true
			taken(listOf(statement(revoked = -5, what = CertificateStatus.UNKNOWN))) shouldBe true
			taken(listOf(statement(revoked = -5, answerer = responder))) shouldBe false
			taken(listOf(statement(revoked = -5, answerer = signer))) shouldBe true
			taken(listOf(statement(revoked = -5, made = -4, why = hold), statement())) shouldBe true
			taken(listOf(statement(revoked = -5, made = -4, why = hold))) shouldBe false
		}

		test("a valid timestamp of a trusted authority from before that proves that the answer is older") {
			taken(revoked, timestamp()) shouldBe true
			taken(revoked, timestamp(made = -4), timestamp()) shouldBe true
			taken(revoked, timestamp(made = -4)) shouldBe false
			taken(revoked, timestamp(valid = false)) shouldBe false
			taken(revoked, timestamp(covered = "R-another")) shouldBe false
			taken(revoked, timestamp(authority = null)) shouldBe false
			taken(revoked, timestamp(authority = stranger)) shouldBe false
			taken(revoked, timestamp(authority = tsaRoot)) shouldBe false
			taken(revoked, timestamp(), type = TrustedCertificateType.TSA) shouldBe true
			taken(revoked, timestamp(), type = TrustedCertificateType.CA) shouldBe false
			listOf(stamper, tsa).forEach { taken(revoked, timestamp(), revokedStamper = it) shouldBe false }
			taken(revoked, timestamp(), revokedStamper = tsaRoot) shouldBe true
		}

		test("a timestamp proves nothing while only a revoked responder vouches for its authority") {
			val good = responder
			val vouched = statement(made = -3, answerer = asking)
			listOf(
				listOf(vouched) to false,
				listOf(vouched, statement(made = -2)) to true,
				listOf(statement(made = -2), vouched) to true,
				listOf(vouched, statement(made = -4)) to false,
				listOf(vouched, statement(made = -2, valid = false)) to false,
				listOf(vouched, statement(made = -2, answerer = good)) to true,
				listOf(statement(made = -3, answerer = good)) to true,
			).forEachIndexed { number, (ofStamper, proves) ->
				listOf(stamper, tsa).forEach { owner ->
					val validation =
						knowing(revoked, timestamp(), revokedStamper = owner, ofStamper = ofStamper)
					withClue(number) {
						verifierWith(rule(asking, good), validation, tsaRoot).takeTheAnswer() shouldBe proves
					}
				}
			}
			val trusted = knowing(revoked, timestamp(), revokedStamper = tsaRoot, ofStamper = listOf(vouched))
			verifierWith(rule(asking, good), trusted, tsaRoot).takeTheAnswer() shouldBe true
		}

		test("a responder that needs no revocation data vouches for the authority of a timestamp whatever is said") {
			val vouched = statement(made = -3, answerer = responder)
			val validation = knowing(revoked, timestamp(), revokedStamper = stamper, ofStamper = listOf(vouched))
			every { validation.getRevocationData(token(responder)) } returns revoked

			verifierWith(rule(asking, responder), validation, tsaRoot).takeTheAnswer() shouldBe true
		}

		test("nor does it while the key behind the responder that vouches for its authority was revoked") {
			val renewed = lab.authority("Issuing CA", issuing)
			val under = lab.certificate("New responder", renewed, ocspSigning = true)
			val vouched = statement(made = -3, answerer = under)

			listOf(revoked to false, listOf(statement()) to true).forEach { (ofKey, proves) ->
				val validation = knowing(revoked, timestamp(), revokedStamper = stamper, ofStamper = listOf(vouched))
				every { validation.processedCertificates } returns
					listOf(issuing, renewed, stamper, tsa, tsaRoot).map { token(it) }.toSet()
				every { validation.getRevocationData(token(renewed)) } returns ofKey
				every { validation.currentTime } returns lab.day(0)

				verifierWith(rule(asking, under), validation, tsaRoot).takeTheAnswer() shouldBe proves
			}
		}

		test("the first revocation decides when the key behind the signer was revoked as well") {
			val renewed = lab.authority("Issuing CA", issuing)
			val under = lab.certificate("New responder", renewed, ocspSigning = true, noCheck = false)
			val byKey = read(lab.ocspResponse(signer, issuing, under))

			/** Whether the answer counts when a timestamp from the day [stamped] covers it. */
			fun counts(ofSigner: Int?, ofKey: Int?, stamped: Int): Boolean {
				val validation = validation(issuing, renewed, stamper, tsa, tsaRoot)
				every { validation.getRevocationData(token(under)) } returns listOf(statement(revoked = ofSigner))
				every { validation.getRevocationData(token(renewed)) } returns listOf(statement(revoked = ofKey))
				every { validation.currentTime } returns lab.day(0)
				every { validation.processedTimestamps } returns
					setOf(timestamp(made = stamped, covered = byKey.dssIdAsString))
				return verifierWith(rule(under), validation, tsaRoot)
					.isRevocationDataFresh(byKey, lab.day(-1), Context.SIGNATURE)
			}

			counts(null, null, stamped = -1) shouldBe true
			listOf(-5 to -3, -3 to -5, null to -5, -5 to null).forEach { (ofSigner, ofKey) ->
				withClue(ofSigner to ofKey) {
					counts(ofSigner, ofKey, stamped = -4) shouldBe false
					counts(ofSigner, ofKey, stamped = -6) shouldBe true
				}
			}
		}

		test("a certificate of the key behind the signer that has expired vouches for older answers alone") {
			val key = lab.newKey()
			val (expired, good) = listOf(-5, 5).map { until ->
				lab.certificate(
					"Issuing CA",
					issuing,
					BasicConstraints(true),
					lab.authorityUsage,
					until = lab.day(until),
					key = key,
				)
			}
			val under = lab.certificate("New responder", expired, ocspSigning = true)
			val byKey = read(lab.ocspResponse(signer, issuing, under))

			/** Whether the answer counts when the [keys] are known and a timestamp from the day [stamped] covers it. */
			fun counts(vararg keys: TestPki.Leaf, stamped: Int): Boolean {
				val validation = validation(issuing, stamper, tsa, tsaRoot, *keys)
				every { validation.currentTime } returns lab.day(0)
				every { validation.processedTimestamps } returns
					setOf(timestamp(made = stamped, covered = byKey.dssIdAsString))
				return verifierWith(rule(under), validation, tsaRoot)
					.isRevocationDataFresh(byKey, lab.day(-1), Context.SIGNATURE)
			}

			counts(expired, stamped = -4) shouldBe false
			counts(expired, stamped = -6) shouldBe true
			counts(expired, good, stamped = -4) shouldBe true
		}

		test("after two verdicts that disagree no timestamp proves anything") {
			val timestamps = List(4) { timestamp(identifier = "T-${it + 1}") }.toTypedArray()
			val verifier = verifierWith(rule(asking, responder), knowing(revoked, *timestamps), tsaRoot)

			verifier.takeTheAnswer() shouldBe true
			verifier.agreesOnProofs(setOf("T-2", "T-3", "T-4")) shouldBe false
			verifier.takeTheAnswer() shouldBe true
			verifier.agreesOnProofs(setOf("T-3", "T-4")) shouldBe false
			verifier.takeTheAnswer() shouldBe false
			verifier.agreesOnProofs(emptySet()) shouldBe true
		}

		test("a timestamp that a verdict did not accept proves nothing from then on") {
			val verifier = verifierWith(rule(asking, responder), knowing(revoked, timestamp()), tsaRoot)

			verifier.takeTheAnswer() shouldBe true
			verifier.agreesOnProofs(setOf("T-1", "T-2")) shouldBe true
			verifier.takeTheAnswer() shouldBe true
			verifier.agreesOnProofs(setOf("T-2")) shouldBe false
			verifier.takeTheAnswer() shouldBe false
			verifier.agreesOnProofs(emptySet()) shouldBe true
			verifier.agreesOnProofs(setOf("T-1")) shouldBe true
			verifier.takeTheAnswer() shouldBe false
		}

		test("a verdict may refuse a timestamp that DSS took for proof, and may find that out in two steps") {
			val (first, second) = List(2) { timestamp(identifier = "T-${it + 1}") }
			val verifier = verifierWith(rule())

			/** Whether each of the timestamps may still prove something. */
			fun mayProve() = listOf(first, second).map(verifier::mayProve)

			mayProve() shouldBe listOf(true, true)
			verifier.noteProof(first)
			verifier.agreesOnProofs(setOf("T-1", "T-2")) shouldBe true
			verifier.agreesOnProofs(setOf("T-2")) shouldBe false
			mayProve() shouldBe listOf(false, false)

			val other = verifierWith(rule()).apply { noteProof(first) }
			other.agreesOnProofs(setOf("T-2")) shouldBe false
			listOf(first, second).map(other::mayProve) shouldBe listOf(false, true)
			other.agreesOnProofs(setOf("T-2")) shouldBe true
		}

		test("what DSS takes for proof once the data is gathered matters to no verdict") {
			val gathering = knowing(emptyList())
			val verifier = verifierWith(rule(), gathering).apply { checkAllResponders(gathering) }

			verifier.setValidationContext(knowing(emptyList()))
			verifier.noteProof(timestamp(identifier = "T-1"))
			verifier.agreesOnProofs(emptySet()) shouldBe true

			verifier.noteProof(timestamp(identifier = "T-1"))
			verifier.agreesOnProofs(emptySet()) shouldBe false
		}

		test("the authority of a timestamp is not valid any more once it was revoked, whatever older data says") {
			val chain = listOf(stamper, tsa, tsaRoot).map { token(it) }

			/** Whether it is for a timestamp that is known to exist since the day [known], by the data [ofStamper]. */
			fun isValid(
				vararg ofStamper: RevocationToken<*>,
				known: Int = 0,
				context: Context = Context.TIMESTAMP,
				trusted: TestPki.Leaf = tsaRoot,
			): Boolean {
				val validation = knowing(emptyList(), revokedStamper = stamper, ofStamper = ofStamper.toList())
				return verifierWith(rule(asking, responder), validation, trusted).apply {
					setAcceptTimestampCertificatesWithoutRevocation(true)
					setAcceptRevocationCertificatesWithoutRevocation(true)
				}.isCertificateChainValid(chain, lab.day(known), context)
			}

			val old = statement(made = -8)
			val telling = statement(made = 0, revoked = -5)
			isValid(old) shouldBe true
			isValid(old, telling) shouldBe false
			isValid(old, telling, known = -4) shouldBe false
			isValid(old, telling, known = -6) shouldBe true
			isValid(old, telling, context = Context.REVOCATION) shouldBe true
			isValid(old, telling, trusted = stamper) shouldBe true
		}

		test("a verdict disagrees only about the timestamps that were needed for proof") {
			listOf(emptyList(), listOf(statement())).forEach { statements ->
				val verifier = verifierWith(rule(asking, responder), knowing(statements, timestamp()), tsaRoot)

				verifier.takeTheAnswer() shouldBe true
				verifier.agreesOnProofs(emptySet()) shouldBe true
			}
		}
	}

	context("newer data on the signer") {
		val asking = lab.certificate("Asking responder", issuing, ocspSigning = true, noCheck = false)
		val tsaRoot = lab.authority("TSA root")
		val stamper = lab.certificate("Stamper", tsaRoot, timeStamping = true)
		val revokedStamper = lab.certificate("Revoked stamper", tsaRoot, timeStamping = true)

		/**
		 * What the list of [issuer] from the day [made], which names the [revoked] certificates, says of [about]. When
		 * it is [silent], it does not say whether it reports on certificates that expired.
		 */
		fun list(
			made: Int,
			vararg revoked: Pair<TestPki.Leaf, Date>,
			about: TestPki.Leaf = asking,
			issuer: TestPki.Leaf = issuing,
			inDocument: Boolean = true,
			silent: Boolean = false,
		): CRLToken {
			val list = ExternalResourcesCRLSource(InMemoryDocument(lab.revocationList(issuer, -made, *revoked)))
			return spyk(list.getRevocationToken(token(about), token(issuer)) as CRLToken) {
				every { isInternal } returns inDocument
				if (silent) every { expiredCertsOnCRL } returns null
			}
		}

		/**
		 * An operation that finds a [list] online, and an [ocspAnswer] before it, which tell of [about].
		 *
		 * @property about The certificate in question.
		 * @property by The signer of [ofSigner], when that is another.
		 * @property ofSigner The answer that rests on the certificate.
		 */
		class Operation(
			val about: TestPki.Leaf = asking,
			val by: TestPki.Leaf = about,
			val ofSigner: OCSPToken = read(lab.ocspResponse(signer, issuing, by)),
			ocspAnswer: () -> OCSPToken? = { null },
			list: () -> CRLToken?,
		) {
			/** What was asked for, in order. */
			val asked = mutableListOf<String>()

			private val sources: CertificateVerifier = mockk {
				every { trustedCertSources } returns ListCertificateSource()
				every { trustAnchorVerifier } returns TrustAnchorVerifier.createDefaultTrustAnchorVerifier()
				every { ocspSource } returns mockk {
					every { getRevocationToken(token(about), token(issuing)) } answers {
						asked += "OCSP"
						ocspAnswer()
					}
				}
				every { crlSource } returns mockk {
					every { getRevocationToken(token(about), token(issuing)) } answers {
						asked += "CRL"
						list()
					}
				}
			}

			/**
			 * Whether the answer counts, asked twice, in a validation that holds [statements] and [timestamps]. It
			 * tells of the signer once it was given it, as DSS leaves out what it was not given. Of the timestamp
			 * authority it holds [ofStamper]. An [offline] validation is that of a copy of the verifier.
			 */
			fun counts(
				statements: List<RevocationToken<*>>,
				vararg timestamps: TimestampToken,
				ofStamper: List<RevocationToken<*>> = emptyList(),
				offline: Boolean = false,
			): Boolean {
				val held = statements.toMutableList()
				var given = false
				val validation = validation(issuing, about, stamper, revokedStamper, tsaRoot)
				every { validation.addCertificateTokenForVerification(token(about)) } answers { given = true }
				every { validation.currentTime } returns Date()
				every { validation.processedTimestamps } returns timestamps.toSet()
				every { validation.getRevocationData(token(about)) } answers {
					if (given) held.toList() else emptyList()
				}
				every { validation.getRevocationData(token(stamper)) } returns ofStamper
				every { validation.getRevocationData(token(revokedStamper)) } returns
					listOf(list(0, revokedStamper to lab.day(-1), about = revokedStamper, issuer = tsaRoot))
				every { validation.addRevocationTokenForVerification(any()) } answers {
					held += firstArg<RevocationToken<*>>()
				}
				val verifier = verifierWith(rule(by, responder), validation, issuing, tsaRoot, online = sources)
				if (offline) verifier.setTrustAnchorVerifier(TrustAnchorVerifier.createDefaultTrustAnchorVerifier())
				return List(2) { verifier.isRevocationDataFresh(ofSigner, lab.day(-9), Context.SIGNATURE) }
					.distinct().single()
			}

			/** A timestamp of [authority] from the time [made] that covers the answer. */
			fun timestamp(made: Date, authority: TestPki.Leaf = stamper): TimestampToken = mockk {
				every { dssIdAsString } returns "T-${made.time}"
				every { generationTime } returns made
				every { isValid } returns true
				every { creationDate } returns made
				every { issuerX500Principal } returns null
				every { isSignedBy(any<CertificateToken>()) } answers {
					firstArg<CertificateToken>() == token(authority)
				}
				every { timestampedReferences } returns
					listOf(TimestampedReference(ofSigner.dssIdAsString, TimestampedObjectType.REVOCATION))
			}
		}

		test("it is asked for once when the lists in the document are older than the answer") {
			val list = list(-2)
			val forged = read(lab.ocspResponse(signer, issuing, responder))
			listOf<(Operation) -> Pair<List<RevocationToken<*>>, List<TimestampToken>>>(
				{ listOf(list) to emptyList() },
				{ emptyList<RevocationToken<*>>() to emptyList() },
				{ listOf(list, forged) to emptyList() },
				{ listOf(list) to listOf(it.timestamp(Date(list.productionDate.time + 1))) },
				{ listOf(list) to listOf(it.timestamp(Date(list.productionDate.time - 1), revokedStamper)) },
			).forEachIndexed { number, held ->
				val operation = Operation { list(0, asking to lab.day(-3)) }
				val (statements, timestamps) = held(operation)
				withClue(number) {
					operation.counts(statements, *timestamps.toTypedArray()) shouldBe false
					operation.asked shouldBe listOf("OCSP", "CRL")
				}
			}
		}

		test("it is not asked for when a list is as new as the answer or was downloaded before") {
			val list = list(-2)
			listOf<(Operation) -> Pair<List<RevocationToken<*>>, List<TimestampToken>>>(
				{ listOf(list(-4), list) to listOf(it.timestamp(lab.day(0)), it.timestamp(list.productionDate)) },
				{ listOf(list(-2, inDocument = false)) to emptyList() },
			).forEachIndexed { number, held ->
				val operation = Operation { list(0, asking to lab.day(-3)) }
				val (statements, timestamps) = held(operation)
				withClue(number) {
					operation.counts(statements, *timestamps.toTypedArray()) shouldBe true
					operation.asked.shouldBeEmpty()
				}
			}
		}

		test("it is not asked for in an offline validation, where what the document holds decides") {
			val operation = Operation { list(0, asking to lab.day(-3)) }

			operation.counts(listOf(list(-2)), offline = true) shouldBe true
			operation.asked.shouldBeEmpty()
		}

		test("it is asked for about the key behind the signer as well, whatever the signer's certificate says") {
			val renewed = lab.authority("Issuing CA", issuing)
			val copy = lab.certificate("Issuing CA", noCheck = true, key = lab.keyOf(renewed))
			val under = lab.certificate("New responder", renewed, ocspSigning = true)

			listOf(renewed, copy, under).forEach { answerer ->
				/** Whether the answer counts when a timestamp from the day [stamped] covers it, if from any. */
				fun counts(stamped: Int?, vararg revoked: Pair<TestPki.Leaf, Date>): Boolean {
					val operation = Operation(renewed, answerer) { list(0, *revoked, about = renewed) }
					val timestamps = listOfNotNull(stamped).map { operation.timestamp(lab.day(it)) }
					return operation.counts(listOf(list(-5, about = renewed)), *timestamps.toTypedArray())
						.also { operation.asked shouldBe listOf("OCSP", "CRL") }
				}

				withClue(answerer.certificate) {
					counts(null) shouldBe true
					counts(null, renewed to lab.day(-3)) shouldBe false
					counts(-2, renewed to lab.day(-3)) shouldBe false
					counts(-4, renewed to lab.day(-3)) shouldBe true
				}
			}
		}

		test("it also tells whether a timestamp still proves the age of the answer") {
			val vouched = mockk<OCSPToken> {
				every { status } returns CertificateStatus.GOOD
				every { reason } returns null
				every { isValid } returns true
				every { productionDate } returns lab.day(-3)
				every { revocationType } returns RevocationType.OCSP
				every { relatedCertificate } returns token(stamper)
				every { issuerCertificateToken } returns token(asking)
			}
			listOf(emptyList<RevocationToken<*>>() to true, listOf(vouched) to false).forEach { (ofStamper, proves) ->
				val operation = Operation { list(0, asking to lab.day(-1)) }

				val timestamp = operation.timestamp(lab.day(-2))
				operation.counts(listOf(list(-4)), timestamp, ofStamper = ofStamper) shouldBe proves
				operation.asked shouldBe listOf("OCSP", "CRL")
			}
		}

		test("the answer counts as before when nothing newer, or nothing that may be relied on, can be had") {
			val ofStranger = read(lab.ocspResponse(signer, issuing, signer))
			listOf(
				Operation { null },
				Operation(ocspAnswer = { throw DSSExternalResourceException("Not now") }) {
					throw DSSExternalResourceException("Not now either")
				},
				Operation(ocspAnswer = { ofStranger }) { list(-1) },
			).forEachIndexed { number, operation ->
				withClue(number) {
					operation.counts(listOf(list(-2))) shouldBe true
					operation.asked shouldBe listOf("OCSP", "CRL")
				}
			}
		}

		test("a list that DSS would refuse because the signer expired tells of its revocation all the same") {
			val expired = lab.certificate("Expired", issuing, ocspSigning = true, noCheck = false, until = lab.day(-1))
			val answer = read(lab.ocspResponse(signer, issuing, expired, made = lab.day(-2), asOf = lab.day(-2)))
			val before = listOf(list(-3, about = expired))

			Operation(expired, ofSigner = answer) { list(0, about = expired, silent = true) }
				.counts(before) shouldBe true
			Operation(expired, ofSigner = answer) { list(0, expired to lab.day(-4), about = expired, silent = true) }
				.counts(before) shouldBe false
		}
	}

	context("the signers of all answers") {
		val signers = listOf("First", "Second").map {
			lab.certificate("$it responder", issuing, ocspSigning = true, noCheck = false)
		}
		val (first, second) = signers.map { read(lab.ocspResponse(signer, issuing, it)) }

		/** A validation that holds the answer [first], and [late] once it was run again. */
		fun holding(late: OCSPToken? = null): ValidationContext {
			val processed = linkedSetOf<RevocationToken<*>>(first)
			return validation(issuing).also { validation ->
				every { validation.currentTime } returns Date()
				every { validation.processedRevocations } answers { processed.toSet() }
				every { validation.getRevocationData(any()) } answers {
					processed.filter { it.relatedCertificate == firstArg<CertificateToken>() }
				}
				every { validation.addRevocationTokenForVerification(any()) } answers {
					processed += firstArg<RevocationToken<*>>()
				}
				every { validation.validate() } answers { late?.let { processed += it } }
			}
		}

		/** The verifier when the revocation list online, if it is [published], names no certificate. */
		fun verifierFor(asked: MutableList<CertificateToken>, published: Boolean): OcspResponderVerifier {
			val sources = mockk<CertificateVerifier> {
				every { trustedCertSources } returns ListCertificateSource()
				every { trustAnchorVerifier } returns TrustAnchorVerifier.createDefaultTrustAnchorVerifier()
				every { ocspSource } returns null
				every { crlSource } returns mockk {
					every { getRevocationToken(any(), token(issuing)) } answers {
						asked += firstArg<CertificateToken>()
						val list = InMemoryDocument(lab.revocationList(issuing))
						if (!published) null
						else ExternalResourcesCRLSource(list).getRevocationToken(firstArg(), token(issuing)) as CRLToken
					}
				}
			}
			return verifierWith(rule(*signers.toTypedArray()), null, issuing, online = sources)
		}

		test("those of answers that turn up on the way are checked too") {
			val asked = mutableListOf<CertificateToken>()

			verifierFor(asked, published = true).checkAllResponders(holding(late = second))

			asked shouldBe signers.map { token(it) }
		}

		test("newer data is asked for once in a validation, and again in the next one") {
			val asked = mutableListOf<CertificateToken>()
			val verifier = verifierFor(asked, published = false)
			val validation = holding()

			repeat(2) { verifier.checkAllResponders(validation) }
			asked shouldBe listOf(token(signers.first()))
			verifier.checkAllResponders(holding())
			asked shouldBe List(2) { token(signers.first()) }
		}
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

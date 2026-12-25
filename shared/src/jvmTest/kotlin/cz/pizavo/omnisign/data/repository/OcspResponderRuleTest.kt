package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.X500PrincipalHelper
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.bouncycastle.asn1.x509.BasicConstraints
import java.util.Date

/**
 * Verifies whom [OcspResponderRule] lets answer for a certificate: its issuer, a marked responder of the
 * issuer or of an authority above it, and one that is trusted for itself; also after an authority renewed
 * its key, and not when the certificate's own holder made the authority or the responder up.
 */
class OcspResponderRuleTest : FunSpec({

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	val any = TrustedCertificateType.ANY
	val ca = TrustedCertificateType.CA
	val tsa = TrustedCertificateType.TSA
	val root = lab.authority("Root")
	val issuing = lab.authority("Issuing CA", root)
	val signer = lab.certificate("Signer", issuing)
	val otherRoot = lab.authority("Other root")
	val everybody = listOf(root, issuing, signer, otherRoot)

	/** The certificate of this owner as DSS holds it. */
	fun TestPki.Leaf.token() = CertificateToken(certificate)

	/** A certificate called [name] that [issuer] issued to a responder, or the responder to itself. */
	fun responder(name: String, issuer: TestPki.Leaf?) = lab.certificate(name, issuer, ocspSigning = true)

	/**
	 * What the rule says to [question] when the user trusts [stored] and a trusted list names [listed], and the
	 * certificates of [more] are known beside the usual ones.
	 */
	fun <T> asked(
		stored: List<Pair<TestPki.Leaf, TrustedCertificateType>>,
		listed: List<TestPki.Leaf>,
		more: List<TestPki.Leaf>,
		question: OcspResponderRule.((X500PrincipalHelper) -> Collection<CertificateToken>) -> T,
	): T {
		val onList = listed.map { it.token() }
		val known = (everybody + more + stored.map { it.first } + listed).map { it.token() }
		return OcspResponderRule(stored.map { (owner, type) -> owner.token() to type }) { certificate ->
			onList.filter { it.entityKey == certificate.entityKey }
		}.question { name -> known.filter { it.subject.principal == name.principal } }
	}

	/**
	 * Whether [answerer] may answer for [subject] in an answer that was [made] then, when the user trusts [stored]
	 * and a trusted list names [listed], and the certificates of [more] are known beside the usual ones.
	 */
	fun mayAnswer(
		answerer: TestPki.Leaf,
		subject: TestPki.Leaf = signer,
		stored: List<Pair<TestPki.Leaf, TrustedCertificateType>> = listOf(root to ca, otherRoot to ca),
		listed: List<TestPki.Leaf> = emptyList(),
		more: List<TestPki.Leaf> = emptyList(),
		made: Date = Date(),
	): Boolean = asked(stored, listed, more + answerer) { mayAnswer(answerer.token(), subject.token(), made, it) }

	test("the issuer may answer itself, and no other authority may, not even one above it") {
		mayAnswer(issuing) shouldBe true
		mayAnswer(root, subject = issuing) shouldBe true
		mayAnswer(root) shouldBe false
		mayAnswer(otherRoot) shouldBe false
		val old = lab.versionOne("Old CA")
		val oldSigner = lab.certificate("Signer", old)
		val oldResponder = responder("Responder", old)
		mayAnswer(old, subject = oldSigner, stored = listOf(old to ca)) shouldBe true
		mayAnswer(oldResponder, subject = oldSigner, stored = listOf(old to ca), more = listOf(old)) shouldBe true
	}

	test("the issuer of a certificate is the known one whose key signed it") {
		val others = listOf(lab.authority("Issuing CA", root), lab.authority("Other CA", key = lab.keyOf(issuing)))
		val rule = OcspResponderRule(emptyList()) { emptyList() }

		/** The issuer of the signer when the certificates of [known] are known. */
		fun issuerAmong(vararg known: TestPki.Leaf): CertificateToken? = rule.issuerOf(signer.token()) { name ->
			known.map { it.token() }.filter { it.subject.principal == name.principal }
		}

		issuerAmong(*others.toTypedArray(), issuing) shouldBe issuing.token()
		issuerAmong(*others.toTypedArray()) shouldBe null
	}

	test("an authority whose certificate does not say so has no responders unless it is trusted") {
		val old = lab.versionOne("Old CA", root)
		val person = lab.certificate("Person", root)
		val issuedByOld = lab.certificate("Signer", old)
		val issuedByPerson = lab.certificate("Signer", person)

		mayAnswer(responder("Responder", old), subject = issuedByOld, more = listOf(old)) shouldBe false
		mayAnswer(responder("Responder", root), subject = issuedByOld, more = listOf(old)) shouldBe false
		mayAnswer(old, subject = issuedByOld, more = listOf(old)) shouldBe true
		mayAnswer(responder("Responder", old), subject = issuedByOld, stored = listOf(old to tsa)) shouldBe true
		mayAnswer(responder("Responder", old), subject = issuedByOld, listed = listOf(old)) shouldBe true
		mayAnswer(responder("Responder", person), subject = issuedByPerson, more = listOf(person)) shouldBe false
	}

	test("a responder may answer when the issuer or an authority above it issued its marked certificate") {
		mayAnswer(responder("Responder", issuing)) shouldBe true
		mayAnswer(responder("Responder", root)) shouldBe true
		mayAnswer(responder("Responder", root), subject = issuing) shouldBe true
		mayAnswer(responder("Responder", otherRoot)) shouldBe false
		mayAnswer(responder("Responder", null)) shouldBe false
		mayAnswer(responder("Responder", lab.certificate("Colleague", issuing))) shouldBe false
	}

	test("nobody else whose certificate the issuer issued may answer, and the certificate itself never may") {
		mayAnswer(lab.certificate("Colleague", issuing)) shouldBe false
		mayAnswer(lab.certificate("Timestamper", issuing, timeStamping = true)) shouldBe false
		mayAnswer(signer) shouldBe false
		mayAnswer(lab.certificate("Signer", issuing, ocspSigning = true, key = lab.keyOf(signer))) shouldBe false
		mayAnswer(issuing, subject = issuing) shouldBe false
	}

	test("a responder the user trusts may answer when its own certificate is marked and trusted for signatures") {
		val marked = responder("Local responder", null)
		val unmarked = lab.certificate("Person")
		val pretender = lab.certificate("Person", ocspSigning = true, key = lab.keyOf(unmarked))

		listOf(any to true, ca to true, tsa to false).forEach { (type, allowed) ->
			withClue(type) {
				mayAnswer(marked, stored = listOf(root to ca, marked to type)) shouldBe allowed
				mayAnswer(unmarked, stored = listOf(root to ca, unmarked to type)) shouldBe false
				mayAnswer(pretender, stored = listOf(root to ca, unmarked to type)) shouldBe false
			}
		}
	}

	test("a responder a trusted list names may answer") {
		val listed = lab.certificate("Listed responder")

		mayAnswer(listed, listed = listOf(listed)) shouldBe true
		mayAnswer(listed) shouldBe false
		mayAnswer(signer, listed = listOf(signer)) shouldBe false
	}

	test("of the authorities above the issuer, only the trusted ones have responders") {
		val middle = lab.authority("Middle CA", root)
		val low = lab.authority("Low CA", middle)
		val subject = lab.certificate("Signer", low)
		val more = listOf(middle, low)

		mayAnswer(responder("Responder", low), subject = subject, more = more) shouldBe true
		mayAnswer(responder("Responder", middle), subject = subject, more = more) shouldBe false
		mayAnswer(responder("Responder", root), subject = subject, more = more) shouldBe true
		listOf(any, ca).forEach { type ->
			val stored = listOf(root to ca, middle to type)
			mayAnswer(responder("Responder", middle), subject = subject, stored = stored, more = more) shouldBe true
			mayAnswer(responder("Responder", root), subject = subject, stored = stored, more = more) shouldBe true
		}
		mayAnswer(responder("Responder", middle), subject, listed = listOf(middle), more = more) shouldBe true
	}

	test("a responder of the root may answer when the issuer is trusted too") {
		listOf(any, ca, tsa).forEach { type ->
			withClue(type) {
				mayAnswer(responder("Responder", root), stored = listOf(root to ca, issuing to type)) shouldBe true
			}
		}
		mayAnswer(responder("Responder", root), stored = listOf(issuing to ca), listed = listOf(root)) shouldBe true
		mayAnswer(responder("Responder", root), stored = listOf(root to ca), listed = listOf(issuing)) shouldBe true
		mayAnswer(responder("Responder", root), stored = listOf(issuing to ca)) shouldBe false
	}

	val timeRoot = lab.authority("Time root")

	mapOf(
		"a person with a certificate of version 1" to lab.versionOne("Old person", issuing),
		"an authority trusted for timestamps only" to timeRoot,
		"another authority of the same root" to lab.authority("Sibling CA", root),
	).forEach { (who, outsider) ->
		test("$who has no responders for others, whatever copies of the authorities it issues") {
			val answerer = responder("Responder", outsider)
			val copies = lab.copiesBy(outsider, issuing, root)
			val trust = listOf(root to ca, timeRoot to tsa)

			(copies.map { listOf(it) } + listOf(copies, emptyList())).forEach { some ->
				listOf(trust, trust + (issuing to ca)).forEach { stored ->
					withClue("${some.map { it.certificate.subjectX500Principal }}, ${stored.size} trusted") {
						mayAnswer(answerer, stored = stored, more = some + outsider) shouldBe false
						mayAnswer(outsider, stored = stored, more = some + outsider) shouldBe false
					}
				}
				val byList = listOf(timeRoot to tsa)
				mayAnswer(answerer, stored = byList, listed = listOf(root), more = some + outsider) shouldBe false
			}
		}
	}

	test("an authority trusted for signers has responders for what it vouches for, unless that is trusted itself") {
		val sibling = lab.authority("Sibling CA", root)
		val listing = listOf(sibling)
		val bySibling = lab.copiesBy(sibling, issuing) + sibling
		val byOther = lab.copiesBy(otherRoot, issuing)
		val rootByOther = lab.copiesBy(otherRoot, root)
		val both = listOf(root to ca, otherRoot to ca)

		mayAnswer(responder("Responder", sibling), listed = listing, more = bySibling) shouldBe true
		mayAnswer(responder("Responder", sibling), listed = listing, more = listOf(sibling)) shouldBe false
		mayAnswer(responder("Responder", otherRoot), stored = both, more = byOther) shouldBe true
		mayAnswer(responder("Responder", otherRoot), stored = both + (issuing to ca), more = byOther) shouldBe false
		mayAnswer(responder("Responder", otherRoot), stored = both, listed = listOf(issuing), more = byOther) shouldBe
			false
		mayAnswer(responder("Responder", otherRoot), stored = both, more = rootByOther) shouldBe false
	}

	test("an authority trusted for timestamps only counts while none trusted for signers is above") {
		val timeIssuing = lab.authority("Time CA", timeRoot)
		val stamper = lab.certificate("Stamper", timeIssuing, timeStamping = true)
		val renewedRoot = lab.authority("Time root")
		val crossSigned = lab.authority("Time CA", root, key = lab.keyOf(timeIssuing))
		val more = listOf(timeRoot, timeIssuing)
		val stored = listOf(root to ca, timeRoot to tsa, renewedRoot to tsa)

		listOf(timeIssuing, timeRoot, renewedRoot).forEach { appointing ->
			mayAnswer(responder("Responder", appointing), stamper, stored = stored, more = more) shouldBe true
		}
		mayAnswer(responder("Responder", root), stamper, stored = stored, more = more) shouldBe false
		mayAnswer(responder("Responder", timeRoot), stamper, stored = listOf(root to ca), more = more) shouldBe false
		listOf(timeIssuing to true, timeRoot to false, renewedRoot to false, root to true)
			.forEach { (appointing, allowed) ->
				withClue(appointing.certificate.subjectX500Principal) {
					val answerer = responder("Responder", appointing)
					mayAnswer(answerer, stamper, stored = stored, more = more + crossSigned) shouldBe allowed
				}
			}
	}

	test("an authority that renewed its key may still answer, itself and through its responders") {
		val renewed = lab.authority("Issuing CA", root)
		val rolledOver = lab.authority("Issuing CA", issuing)
		val stranger = lab.authority("Issuing CA", otherRoot)
		val another = lab.authority("Another CA", root)
		val person = lab.certificate("Issuing CA", root)

		listOf(renewed to true, rolledOver to true, stranger to false, another to false, person to false)
			.forEach { (authority, allowed) ->
				withClue(authority.certificate) {
					val answerer = responder("Responder", authority)
					mayAnswer(authority) shouldBe allowed
					mayAnswer(answerer, more = listOf(authority)) shouldBe allowed
				}
			}
	}

	test("the renewed key of a root counts when that root is trusted too") {
		val renewedRoot = lab.authority("Root")
		val answerer = responder("Responder", renewedRoot)
		val more = listOf(renewedRoot)

		listOf(ca to true, any to true, tsa to false).forEach { (type, allowed) ->
			withClue(type) {
				val stored = listOf(root to ca, renewedRoot to type)
				mayAnswer(answerer, stored = stored, more = more) shouldBe allowed
				mayAnswer(renewedRoot, subject = issuing, stored = stored, more = more) shouldBe allowed
			}
		}
		mayAnswer(answerer, listed = listOf(renewedRoot), more = more) shouldBe true
		mayAnswer(answerer, more = more) shouldBe false
		mayAnswer(renewedRoot, subject = issuing, more = more) shouldBe false
	}

	/** The certificate of the authority called [name] that [issuer] issued and that expired two days ago. */
	fun expired(name: String, issuer: TestPki.Leaf?) =
		lab.certificate(name, issuer, BasicConstraints(true), lab.authorityUsage, until = lab.day(-2))

	test("a renewed key counts for nothing once its certificate has expired, unless that one is trusted itself") {
		val old = expired("Issuing CA", root)
		val more = listOf(old)
		val late = lab.day(-1)

		listOf(old, responder("Responder", old)).forEach { answerer ->
			withClue(answerer.certificate) {
				mayAnswer(answerer, more = more, made = late) shouldBe false
				mayAnswer(answerer, more = more, made = lab.day(-3)) shouldBe true
				mayAnswer(answerer, more = more, made = old.certificate.notAfter) shouldBe true
				mayAnswer(answerer, stored = listOf(root to ca, old to ca), more = more, made = late) shouldBe true
				mayAnswer(answerer, listed = listOf(root, old), more = more, made = late) shouldBe true
			}
		}
	}

	test("whether the issuer or a trusted authority had expired is not for the rule to say") {
		val oldRoot = expired("Old root", null)
		val oldIssuer = expired("Old issuer", oldRoot)
		val subject = lab.certificate("Old signer", oldIssuer)

		listOf(oldIssuer, responder("Responder", oldIssuer), responder("Responder", oldRoot)).forEach { answerer ->
			withClue(answerer.certificate) {
				mayAnswer(
					answerer,
					subject,
					stored = listOf(oldRoot to ca),
					more = listOf(oldIssuer),
					made = lab.day(-1),
				) shouldBe true
			}
		}
	}

	/** The certificates of a renewed key by which alone [answerer] may answer for the signer. */
	fun behind(
		answerer: TestPki.Leaf,
		stored: List<Pair<TestPki.Leaf, TrustedCertificateType>> = listOf(root to ca, otherRoot to ca),
		listed: List<TestPki.Leaf> = emptyList(),
		more: List<TestPki.Leaf> = emptyList(),
		made: Date = Date(),
	): List<CertificateToken> =
		asked(stored, listed, more + answerer) { renewedKeysBehind(answerer.token(), signer.token(), made, it) }

	test("the certificates of a renewed key are told when a signer may answer by that key alone") {
		val renewed = lab.authority("Issuing CA", root)
		val again = lab.authority("Issuing CA", issuing, key = lab.keyOf(renewed))
		val another = lab.authority("Issuing CA", root)
		val copy = lab.certificate("Issuing CA", noCheck = true, key = lab.keyOf(renewed))

		listOf(renewed, copy, responder("Responder", renewed)).forEach { answerer ->
			withClue(answerer.certificate) {
				behind(answerer, more = listOf(renewed, another)) shouldBe listOf(renewed.token())
				behind(answerer, more = listOf(renewed, again, another)) shouldContainExactlyInAnyOrder
					listOf(renewed.token(), again.token())
			}
		}
	}

	test("no key is told of a signer that the issuer or a trusted authority vouches for, or nobody") {
		val renewed = lab.authority("Issuing CA", root)
		val answerer = responder("Responder", renewed)
		val more = listOf(renewed)
		val local = responder("Local responder", null)
		val reissued = lab.authority("Issuing CA", otherRoot, key = lab.keyOf(issuing))
		val old = expired("Issuing CA", root)

		listOf(issuing, reissued, responder("Responder", issuing), responder("Responder", root), local).forEach {
			withClue(it.certificate) { behind(it, more = more + reissued) shouldBe emptyList() }
		}
		listOf(ca, any, tsa).forEach { type ->
			withClue(type) {
				behind(answerer, stored = listOf(root to ca, renewed to type), more = more) shouldBe emptyList()
			}
		}
		behind(answerer, listed = listOf(renewed), more = more) shouldBe emptyList()
		behind(answerer, stored = listOf(root to ca, answerer to ca), more = more) shouldBe emptyList()
		behind(answerer, listed = listOf(answerer), more = more) shouldBe emptyList()
		behind(responder("Responder", old), more = listOf(old), made = lab.day(-1)) shouldBe emptyList()
	}

	test("a renewed key counts for one step only") {
		val once = lab.authority("Issuing CA", issuing)
		val twice = lab.authority("Issuing CA", once)
		val more = listOf(once, twice)

		mayAnswer(responder("Responder", once), more = more) shouldBe true
		mayAnswer(responder("Responder", twice), more = more) shouldBe false
		mayAnswer(twice, more = more) shouldBe false
		mayAnswer(responder("Responder", twice), stored = listOf(root to ca, twice to ca), more = more) shouldBe true
	}

	test("no authority the revoked one made up may answer for it") {
		val own = lab.authority("Own CA", issuing)
		val middle = lab.authority("Middle CA", root)
		val low = lab.authority("Low CA", middle)
		val lowOwn = lab.authority("Own CA", low)
		val rootByOwn = lab.authority("Root", own, key = lab.keyOf(root))
		val middleByOwn = lab.authority("Middle CA", lowOwn, key = lab.keyOf(middle))

		mayAnswer(responder("Responder", issuing), subject = issuing) shouldBe false
		mayAnswer(responder("Responder", own), subject = issuing, more = listOf(own, rootByOwn)) shouldBe false
		mayAnswer(own, subject = issuing, more = listOf(own, rootByOwn)) shouldBe false
		mayAnswer(
			responder("Responder", issuing),
			subject = issuing,
			stored = listOf(issuing to ca),
			more = lab.copiesBy(issuing, root),
		) shouldBe false
		mayAnswer(
			responder("Responder", lowOwn),
			subject = low,
			more = listOf(middle, low, lowOwn, middleByOwn),
		) shouldBe false
		mayAnswer(
			responder("Responder", middle),
			subject = low,
			more = listOf(middle, low, lowOwn, middleByOwn),
		) shouldBe true
	}

	test("an authority two roots stand behind has the responders of both") {
		val crossSigned = lab.authority("Issuing CA", otherRoot, key = lab.keyOf(issuing))

		mayAnswer(responder("Responder", otherRoot), more = listOf(crossSigned)) shouldBe true
		mayAnswer(responder("Responder", root), more = listOf(crossSigned)) shouldBe true
		mayAnswer(
			responder("Responder", otherRoot),
			stored = listOf(root to ca),
			more = listOf(crossSigned),
		) shouldBe false
	}

	test("in a chain that reaches no trusted certificate, only the issuer and its responders may answer") {
		mayAnswer(issuing, stored = emptyList()) shouldBe true
		mayAnswer(responder("Responder", issuing), stored = emptyList()) shouldBe true
		mayAnswer(responder("Responder", root), stored = emptyList()) shouldBe false
		mayAnswer(responder("Responder", otherRoot), stored = emptyList()) shouldBe false
	}

	test("a trusted certificate that is no authority has no responders, whatever a copy of it says") {
		val person = lab.certificate("Person")
		val forgedPerson = lab.authority("Person", key = lab.keyOf(person))
		val issued = lab.certificate("Issued", forgedPerson)
		val answerer = responder("Responder", forgedPerson)

		mayAnswer(
			answerer,
			subject = issued,
			stored = listOf(person to any),
			more = listOf(forgedPerson),
		) shouldBe false
		mayAnswer(
			answerer,
			subject = issued,
			stored = listOf(person to any),
			listed = listOf(person),
			more = listOf(forgedPerson),
		) shouldBe true
	}
})

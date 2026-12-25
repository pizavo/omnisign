package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.SignatureValidity
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.model.x509.X500PrincipalHelper
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.bouncycastle.asn1.x509.BasicConstraints
import java.security.KeyPairGenerator
import java.security.PublicKey
import java.util.Date
import kotlin.random.Random
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that [OcspResponderRule] checks about one signature for each certificate, however the document's
 * maker chose them, and that it still decides as the [PlainOcspResponderRule] does, which checks each one
 * against every authority of its issuer's name.
 */
class OcspResponderRuleCostTest : FunSpec({

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	/** The [certificates] by their name, as the rule asks for them. */
	fun named(certificates: List<CertificateToken>): (X500PrincipalHelper) -> Collection<CertificateToken> {
		val byName = certificates.groupBy { it.subject.principal }
		return { name -> byName[name.principal].orEmpty() }
	}

	test("the rule decides as the plain one does, whatever certificates there are")
		.config(timeout = 5.minutes, blockingTest = true) {
			val random = Random(6960)
			val holders = listOf("A", "B", "C", "D").flatMap { name -> List(2) { lab.authority(name) } }
			val certificates = List(72) { index ->
				val holder = holders[index % holders.size]
				val isResponder = random.nextInt(3) == 0
				lab.certificate(
					holder.certificate.subjectX500Principal.name.removePrefix("CN="),
					holders.random(random),
					BasicConstraints(random.nextInt(6) > 0),
					lab.authorityUsage,
					ocspSigning = isResponder,
					until = lab.day(random.nextInt(-1, 4)),
					key = lab.keyOf(holder),
				)
			}
			val pool = (certificates + holders).map { CertificateToken(it.certificate) }
			val decisions = mutableListOf<Boolean>()
			val renewedKeys = mutableListOf<Int>()
			val made = lab.day(0)

			repeat(300) { round ->
				val known = pool.shuffled(random).take(random.nextInt(4, 14))
				val stored = known.take(random.nextInt(4)).map { it to TrustedCertificateType.entries.random(random) }
				val listed = known.shuffled(random).take(random.nextInt(3))
				val rule = OcspResponderRule(stored) { certificate ->
					listed.filter { it.entityKey == certificate.entityKey }
				}
				val plain = PlainOcspResponderRule(stored, listed, known)

				known.forEach { signer ->
					known.forEach { certificate ->
						withClue("round $round, ${known.indexOf(signer)} answers for ${known.indexOf(certificate)}") {
							val decision = rule.mayAnswer(signer, certificate, made, named(known))
							decision shouldBe plain.mayAnswer(signer, certificate, made)
							decisions += decision

							val behind = rule.renewedKeysBehind(signer, certificate, made, named(known))
							behind.toSet() shouldBe plain.renewedKeysBehind(signer, certificate, made)
							renewedKeys += behind.size
						}
					}
				}
			}

			decisions.count { it } shouldBeGreaterThan 1000
			decisions.count { !it } shouldBeGreaterThan 1000
			renewedKeys.count { it > 0 } shouldBeGreaterThan 50
			renewedKeys.count { it > 1 } shouldBeGreaterThan 0
		}

	test("no more signatures are checked than there are certificates, however many answers there are")
		.config(timeout = 5.minutes, blockingTest = true) {
			var checks = 0

			/** The certificate of [owner], which counts how often its signature is checked. */
			fun counted(owner: TestPki.Leaf): CertificateToken = object : CertificateToken(owner.certificate) {
				override fun checkIsSignedBy(publicKey: PublicKey): SignatureValidity {
					checks++
					return super.checkIsSignedBy(publicKey)
				}
			}

			val smallKeys = KeyPairGenerator.getInstance("EC").apply { initialize(256) }

			/** A hundred authorities called [name], each with a key of its own, that [issuer] issued. */
			fun hundredCalled(name: String, issuer: TestPki.Leaf) =
				List(100) { lab.authority(name, issuer, smallKeys.generateKeyPair()) }

			val root = lab.authority("Root")
			val issuing = lab.authority("Issuing CA", root)
			val signer = counted(lab.certificate("Signer", issuing))
			val nobody = lab.authority("Nobody")
			val pretendedRoot = lab.authority("Root")
			val known = listOf(
				hundredCalled("Nobody", nobody),
				hundredCalled("Issuing CA", nobody),
				List(100) { lab.copiesBy(nobody, issuing).single() },
				List(100) { lab.copiesBy(pretendedRoot, issuing).single() },
				List(100) { lab.authority("Issuing CA", key = lab.keyOf(issuing)) },
				listOf(issuing, root),
			).flatten().map { counted(it) }
			val rule = OcspResponderRule(listOf(counted(root) to TrustedCertificateType.CA)) { emptyList() }

			/** Whether a responder of [issuer] may answer for the signer. No renewed key is behind any. */
			fun mayAnswer(issuer: TestPki.Leaf): Boolean {
				val responder = counted(lab.certificate("Responder", issuer, ocspSigning = true))
				rule.renewedKeysBehind(responder, signer, Date(), named(known)) shouldBe emptyList()
				return rule.mayAnswer(responder, signer, Date(), named(known))
			}

			repeat(3) {
				mayAnswer(nobody) shouldBe false
				mayAnswer(root) shouldBe true
			}

			checks shouldBeLessThanOrEqual known.size
		}
})

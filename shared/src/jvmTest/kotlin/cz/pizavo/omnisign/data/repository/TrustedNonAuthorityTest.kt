package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import cz.pizavo.omnisign.domain.model.validation.SignatureValidationResult
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import cz.pizavo.omnisign.domain.model.validation.ValidationResult
import eu.europa.esig.dss.enumerations.CertificateSourceType
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.spyk
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.CRLReason
import org.bouncycastle.cert.ocsp.RevokedStatus
import java.util.Date
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies that a certificate in the trust store vouches for what it issued only when it is a certificate
 * authority. The certificate of a person makes that person's own signatures and timestamps trusted, and no
 * others: [DssValidationRepository] gives a signature by a certificate the person issued the verdict it
 * gives when nobody trusts the person.
 *
 * Every document is a real one, and every certificate in it names a revocation list its issuer signed, so
 * that nothing but the missing trust can stand against a signature.
 */
class TrustedNonAuthorityTest : FunSpec({

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	/** What the report says of a signature: its indication and why. */
	fun SignatureValidationResult.verdict(): Pair<ValidationIndication, String?> = indication to subIndication

	val any = TrustedCertificateType.ANY
	val ca = TrustedCertificateType.CA
	val tsa = TrustedCertificateType.TSA
	val noAuthority = LocalizableText.of(MessageKey.VALIDATION_ISSUED_BY_NON_AUTHORITY)
	val realCa = lab.authority("Real CA")

	mapOf(
		"a self-signed certificate" to lab.certificate("Self-signed person"),
		"a self-signed certificate without basic constraints" to lab.certificate("Bare person", constraints = null),
		"a certificate an authority issued" to lab.certificate("Issued person", realCa),
		"an authority's certificate that may not sign certificates" to
			lab.certificate("Limited", constraints = BasicConstraints(true), usage = lab.personalUsage),
	).forEach { (kind, person) ->
		test("$kind makes the signatures by it valid, and none by a certificate below it") {
			val own = lab.signed(person)
			val issued = lab.signed(lab.certificate("Issued", person))
			val throughAuthority = lab.signed(lab.certificate("Nested", lab.authority("Forged CA", person)))

			mapOf(any to ValidationResult.VALID, ca to ValidationResult.VALID, tsa to ValidationResult.INDETERMINATE)
				.forEach { (type, ownResult) ->
					lab.validate(own, person to type).overallResult shouldBe ownResult
					listOf(issued, throughAuthority).forEach { pdf ->
						val report = lab.validate(pdf, person to type)

						report.overallResult shouldBe ValidationResult.INDETERMINATE
						report.signatures.single().verdict() shouldBe lab.validate(pdf).signatures.single().verdict()
						report.signatures.single().errors.first() shouldBe noAuthority
					}
				}
		}
	}

	test("an authority vouches for what it issued, also one whose certificate has no key usage or no extensions") {
		listOf(
			realCa,
			lab.certificate("CA without key usage", constraints = BasicConstraints(true), usage = null),
			lab.versionOne("CA of version 1"),
		).forEach { authority ->
			lab.validate(lab.signed(lab.certificate("Issued", authority)), authority to ca).overallResult shouldBe
				ValidationResult.VALID
		}
	}

	test("a certificate that shares the key and the name of a trusted one cannot make it an authority") {
		val key = lab.newKey()
		val person = lab.certificate("Person", key = key)
		val forged =
			lab.certificate("Person", constraints = BasicConstraints(true), usage = lab.authorityUsage, key = key)
		val pdf = lab.signed(lab.certificate("Issued", forged))

		val report = lab.validate(pdf, person to any)

		report.overallResult shouldBe ValidationResult.INDETERMINATE
		report.signatures.single().errors.first() shouldBe noAuthority
	}

	test("a certificate that shares the key and the name of a trusted authority has the authority's type") {
		val key = lab.newKey()
		val trusted = lab.certificate("CA", constraints = BasicConstraints(true), usage = lab.authorityUsage, key = key)
		val renewed = lab.certificate("CA", constraints = BasicConstraints(true), usage = lab.authorityUsage, key = key)
		val pdf = lab.signed(lab.certificate("Issued", renewed))

		lab.validate(pdf, trusted to ca).overallResult shouldBe ValidationResult.VALID
		lab.validate(pdf, trusted to tsa).run {
			overallResult shouldBe ValidationResult.INDETERMINATE
			signatures.single().policyUntrusted shouldBe true
		}
	}

	test("each signature of a document is judged by its own certificate") {
		val person = lab.certificate("Person")
		val pdf = lab.signed(lab.certificate("Issued", person), document = lab.signed(person))

		val report = lab.validate(pdf, person to any)

		report.overallResult shouldBe ValidationResult.INDETERMINATE
		report.signatures.associate { it.signedBy to it.indication } shouldBe mapOf(
			"Person" to ValidationIndication.TOTAL_PASSED,
			"Issued" to ValidationIndication.INDETERMINATE,
		)
	}

	test("a trusted list decides for itself which certificates vouch for others") {
		val person = lab.certificate("Person")
		val listed = object : CommonTrustedCertificateSource() {
			override fun getCertificateSourceType(): CertificateSourceType = CertificateSourceType.TRUSTED_LIST
		}.apply { addCertificate(DSSUtils.loadCertificate(person.certificate.encoded)) }
		val withList = spyk(lab.factory) {
			every { buildValidationCertificateVerifier(any(), any(), any()) } answers {
				callOriginal().also { it.verifier.addTrustedCertSources(listed) }
			}
		}

		val pdf = lab.signed(lab.certificate("Issued", person))

		lab.validate(pdf, person to any, services = withList).overallResult shouldBe
			ValidationResult.VALID
	}

	test("a trusted timestamp certificate proves with its own timestamps, not with those by one it issued") {
		val signer = lab.certificate("Signer", realCa, until = lab.day(-1))
		val stamper = lab.certificate("Stamper", timeStamping = true)
		val issuedStamper = lab.certificate("Issued stamper", stamper, timeStamping = true)
		val nestedStamper = lab.certificate("Nested stamper", lab.authority("Forged CA", stamper), timeStamping = true)
		val own = lab.signed(signer, stamper, age = 10)
		val issued = lab.signed(signer, issuedStamper, age = 10)
		val nested = lab.signed(signer, nestedStamper, age = 10)

		mapOf(any to ValidationResult.VALID, tsa to ValidationResult.VALID, ca to ValidationResult.INDETERMINATE)
			.forEach { (type, ownResult) ->
				lab.validate(own, realCa to ca, stamper to type).overallResult shouldBe ownResult
				listOf(issued, nested).forEach { pdf ->
					val unknown = lab.validate(pdf, realCa to ca).signatures.single()
					val signature = lab.validate(pdf, realCa to ca, stamper to type).signatures.single()

					signature.verdict() shouldBe unknown.verdict()
					signature.errors.first() shouldBe
						LocalizableText.of(MessageKey.VALIDATION_REJECTED_TIMESTAMP_NO_PROOF)
					signature.timestamps.single().indication shouldBe unknown.timestamps.single().indication
					signature.timestamps.single().errors.first() shouldBe noAuthority
				}
			}
		lab.validate(own, realCa to ca, issuedStamper to tsa).overallResult shouldBe ValidationResult.INDETERMINATE
		lab.validate(issued, realCa to ca, issuedStamper to tsa).overallResult shouldBe ValidationResult.VALID
	}

	test("a timestamp by a certificate a person issued does not hide that the signer was revoked since") {
		val issuer = lab.authority("Revoking CA")
		val signer = lab.certificate("Signer", issuer)
		val stamper = lab.certificate("Stamper")
		val stamped = lab.signed(signer, lab.certificate("Issued stamper", stamper, timeStamping = true), age = 10)
		val pdf = lab.withRevocationData(stamped, listOf(lab.revocationList(issuer, age = 9)))
		lab.published[lab.listPath(issuer)] = lab.revocationList(issuer, revoked = arrayOf(signer to lab.day(-1)))

		val unknown = lab.validate(pdf, issuer to ca).signatures.single()
		val signature = lab.validate(pdf, issuer to ca, stamper to any).signatures.single()

		unknown.indication shouldBe ValidationIndication.INDETERMINATE
		unknown.revocations.map { it.embedded }.toSet() shouldBe setOf(true, false)
		signature.verdict() shouldBe unknown.verdict()
		signature.revocations shouldBe unknown.revocations
	}

	val lateIssuer = lab.authority("Late CA")
	val lateSigner = lab.certificate("Late signer", lateIssuer, ocspPath = "/late")
	val latePerson = lab.certificate("Late person")
	val lateStamper = lab.certificate("Late stamper", latePerson, timeStamping = true)
	val lateRevocation = Date(lab.day(-10).time + 43_200_000L)
	val trustedResponder = lab.certificate("Trusted responder", lateIssuer, ocspSigning = true)

	/**
	 * The revocation list that says the signer's certificate was revoked half a day after the signatures by it
	 * were made. DSS is content with it as long as a timestamp proves that a signature is older than the list.
	 * Otherwise it needs newer revocation data and asks the responder.
	 */
	val lateRevocationList =
		lab.revocationList(lateIssuer, age = 9, revoked = arrayOf(lateSigner to lateRevocation))

	test("what a responder says that only the second validation asks counts for nothing when a person issued it")
		.config(timeout = 2.minutes, blockingTest = true) {
			val pdf = lab.withRevocationData(lab.signed(lateSigner, lateStamper, age = 10), listOf(lateRevocationList))
			val responder = lab.certificate("Late responder", latePerson, ocspSigning = true)
			lab.published["/late"] = lab.ocspResponse(lateSigner, lateIssuer, responder)
			val unknown = lab.validate(pdf, lateIssuer to ca).signatures.single()

			val signature = lab.validate(pdf, lateIssuer to ca, latePerson to any).signatures.single()

			unknown.verdict() shouldBe (ValidationIndication.INDETERMINATE to "REVOKED_NO_POE")
			signature.verdict() shouldBe unknown.verdict()
			signature.revocations shouldBe unknown.revocations
			signature.revocations.associate { it.method to it.accepted } shouldBe mapOf("CRL" to true, "OCSP" to false)
			signature.errors.first() shouldBe LocalizableText.of(MessageKey.VALIDATION_REJECTED_TIMESTAMP_NO_PROOF)
		}

	mapOf("the person" to latePerson, "the signers' authority" to lateIssuer).forEach { (name, above) ->
		test("a timestamp under $name proves nothing when only the second validation learns who issued it")
			.config(timeout = 2.minutes, blockingTest = true) {
				val missing = lab.authority("Missing issuer under $name", above)
				val issuer = lab.withoutIssuers(lab.authority("Issuer under $name", missing))
				val stamper = lab.certificate("Stamper under $name", issuer, timeStamping = true)
				val responder = lab.certificate("Responder under $name", issuer, ocspSigning = true)
				val pdf = lab.stamped(
					lab.withRevocationData(
						lab.signed(lateSigner, stamper, age = 10),
						listOf(lateRevocationList),
						listOf(lab.ocspResponse(stamper, issuer, trustedResponder)),
					),
					lateStamper,
				)
				val revoked = RevokedStatus(lateRevocation, CRLReason.keyCompromise)
				lab.published["/late"] =
					lab.ocspResponse(lateSigner, lateIssuer, responder, revoked, listOf(issuer, missing))
				val unknown = lab.validate(pdf, lateIssuer to ca).signatures.single()

				val signature = lab.validate(pdf, lateIssuer to ca, latePerson to any).signatures.single()

				unknown.verdict() shouldBe (ValidationIndication.INDETERMINATE to "REVOKED_NO_POE")
				signature.verdict() shouldBe unknown.verdict()
				val timestamp = signature.timestamps.single()
				timestamp.policyUntrusted shouldBe (above == lateIssuer)
				(timestamp.indication == ValidationIndication.TOTAL_PASSED) shouldBe timestamp.policyUntrusted
			}
	}

	test("a trusted certificate that is no authority cannot have another one confirm that a certificate is good") {
		val person = lab.certificate("Person")
		val signer = lab.certificate("Signer", realCa, ocspPath = "/ocsp")
		val responder = lab.certificate("Responder", person, ocspSigning = true)
		lab.published["/ocsp"] = lab.ocspResponse(signer, realCa, responder)
		val pdf = lab.signed(signer)

		val report = lab.validate(pdf, realCa to ca, person to any)

		report.signatures.single().verdict() shouldBe lab.validate(pdf, realCa to ca).signatures.single().verdict()
		report.overallResult shouldBe ValidationResult.INDETERMINATE
		report.signatures.single().errors.first() shouldBe noAuthority
	}
})

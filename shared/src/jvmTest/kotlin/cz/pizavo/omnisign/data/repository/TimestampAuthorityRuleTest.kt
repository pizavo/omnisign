package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import cz.pizavo.omnisign.e2e.TestPki
import eu.europa.esig.dss.enumerations.CertificateSourceType
import eu.europa.esig.dss.model.x509.CertificateToken
import eu.europa.esig.dss.spi.DSSUtils
import eu.europa.esig.dss.spi.validation.CommonCertificateVerifier
import eu.europa.esig.dss.spi.x509.CommonTrustedCertificateSource
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe

/**
 * Verifies whom [TimestampAuthorityRule] lets state a time. [RevokedOcspResponderTest] compares it on real documents
 * with the verdict on such timestamps.
 */
class TimestampAuthorityRuleTest : FunSpec({

	val lab = RevocationLab { tempdir() }
	afterSpec { lab.close() }

	val any = TrustedCertificateType.ANY
	val ca = TrustedCertificateType.CA
	val tsa = TrustedCertificateType.TSA

	val root = lab.authority("Root")
	val unit = lab.authority("Unit", root)
	val stamper = lab.certificate("Stamper", unit, timeStamping = true)
	val person = lab.certificate("Person", root)
	val stamperOfPerson = lab.certificate("Stamper of a person", person, timeStamping = true)

	/** The certificate of [leaf] as DSS holds it. */
	fun token(leaf: TestPki.Leaf): CertificateToken = DSSUtils.loadCertificate(leaf.certificate.encoded)

	/**
	 * Whether the first of [chain] may state a time when the last one is trusted as [type], and by a trusted list as
	 * well when it is [listed].
	 */
	fun mayStateTime(type: TrustedCertificateType, vararg chain: TestPki.Leaf, listed: Boolean = false): Boolean {
		val trusted = token(chain.last())
		return TimestampAuthorityRule(listOf(trusted to type)) { listed && it == trusted }
			.mayStateTime(chain.map { token(it) })
	}

	test("an authority states a time when what is above it is trusted for that") {
		mapOf(tsa to true, any to true, ca to false).forEach { (type, may) ->
			mayStateTime(type, stamper, unit, root) shouldBe may
			mayStateTime(type, stamper, unit) shouldBe may
			mayStateTime(type, stamper) shouldBe may
		}
		mayStateTime(ca, stamper, unit, root, listed = true) shouldBe true
	}

	test("a verifier's trusted lists count, whatever the user trusts the same certificate for") {
		mapOf(CertificateSourceType.TRUSTED_LIST to true, CertificateSourceType.TRUSTED_STORE to false)
			.forEach { (kind, may) ->
				val source = object : CommonTrustedCertificateSource() {
					override fun getCertificateSourceType(): CertificateSourceType = kind
				}.apply { addCertificate(token(root)) }
				val verifier = CommonCertificateVerifier().apply { setTrustedCertSources(source) }

				verifier.timestampAuthorityRule(listOf(token(root) to ca))
					.mayStateTime(listOf(stamper, unit, root).map { token(it) }) shouldBe may
			}
	}

	test("a certificate that is not for timestamps states none, whoever trusts it") {
		listOf(tsa, any).forEach { type ->
			mayStateTime(type, person, root) shouldBe false
			mayStateTime(type, person, root, listed = true) shouldBe false
			mayStateTime(type, person) shouldBe false
			mayStateTime(type, root) shouldBe false
		}
	}

	test("a person makes nobody an authority") {
		mayStateTime(any, stamperOfPerson, person, root) shouldBe false
		mayStateTime(any, stamperOfPerson, person, root, listed = true) shouldBe false
		mayStateTime(any, stamperOfPerson, person) shouldBe false
		mayStateTime(any, stamperOfPerson, person, listed = true) shouldBe true
	}

	test("another certificate of the trusted authority is trusted as that one is") {
		val renewed = lab.authority("Root", key = lab.keyOf(root))

		listOf(tsa to true, ca to false).forEach { (type, may) ->
			TimestampAuthorityRule(listOf(token(root) to type)) { false }
				.mayStateTime(listOf(stamper, unit, renewed).map { token(it) }) shouldBe may
		}
	}
})

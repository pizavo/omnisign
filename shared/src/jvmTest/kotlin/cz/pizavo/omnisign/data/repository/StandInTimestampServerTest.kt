package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.pades.PAdESTimestampParameters
import eu.europa.esig.dss.spi.DSSUtils
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.cms.CMSSignedData
import org.bouncycastle.cms.jcajce.JcaSimpleSignerInfoVerifierBuilder
import org.bouncycastle.tsp.TimeStampToken
import java.util.Date
import kotlin.math.abs
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies [StandInTimestampServer]: it gives timestamps by the certificate its anchor holds, for the hash that DSS
 * asks for by itself above all, and nothing it makes is of any use beyond the instance that made it.
 */
class StandInTimestampServerTest : FunSpec({

	val server by lazy { StandInTimestampServer() }
	val certificate by lazy { DSSUtils.loadCertificate(server.anchor.der) }

	test("gives a timestamp of the present, by the certificate that its anchor has a verifier trust") {
		server.anchor.type shouldBe TrustedCertificateType.TSA
		setOf(PAdESTimestampParameters().digestAlgorithm, DigestAlgorithm.SHA256).forEach { algorithm ->
			val digest = DSSUtils.digest(algorithm, "document".toByteArray())

			val token = TimeStampToken(CMSSignedData(server.source.getTimeStampResponse(algorithm, digest).bytes))

			token.validate(JcaSimpleSignerInfoVerifierBuilder().build(certificate.certificate))
			token.timeStampInfo.messageImprintDigest shouldBe digest
			(abs(token.timeStampInfo.genTime.time - Clock.System.now().toEpochMilliseconds()) <
				1.minutes.inWholeMilliseconds) shouldBe true
		}
	}

	test("its certificate is good for timestamps alone, was issued by another name, and never falls due") {
		certificate.certificate.extendedKeyUsage shouldBe listOf(KeyPurposeId.id_kp_timeStamping.id)
		certificate.certificate.criticalExtensionOIDs shouldBe setOf("2.5.29.37")
		certificate.isSelfIssued shouldBe false
		certificate.isValidOn(Date()) shouldBe true
		certificate.notAfter.after(Date((Clock.System.now() + 18_000.days).toEpochMilliseconds())) shouldBe true
	}

	test("another instance has a key of its own") {
		StandInTimestampServer().anchor.fingerprint shouldNotBe server.anchor.fingerprint
	}
})

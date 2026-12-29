package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.config.TrustedCertificateType.ANY
import cz.pizavo.omnisign.domain.model.validation.ValidationIndication
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.engine.spec.tempdir
import io.kotest.matchers.shouldBe
import java.util.Date
import kotlin.time.Duration.Companion.hours

/**
 * Verifies that a timestamp counts whatever signing time its server wrote into it beside the time it states, once an
 * app has prepared BouncyCastle as each does when it starts ([LimitedKeyConverter.installAtStart]). BouncyCastle, from
 * 1.87 on, reads no timestamp in which the two are more than a minute apart unless it is told to.
 */
class TimestampSigningTimeTest : FunSpec({

	val property = "org.bouncycastle.tsp.allow_inconsistent_signing_time"
	val earlier: String? = System.getProperty(property)
	beforeSpec {
		System.clearProperty(property)
		LimitedKeyConverter.installAtStart()
	}
	afterSpec { if (earlier == null) System.clearProperty(property) else System.setProperty(property, earlier) }

	val lab = autoClose(RevocationLab { tempdir() })
	val signers = lab.authority("Signer CA")
	val servers = lab.authority("Timestamp CA")
	val signer = lab.certificate("Signer", signers)
	val server = lab.certificate("Timestamp Server", servers, timeStamping = true)

	test("a timestamp signed an hour before or after the time it states is added to a document and counts in it") {
		val document = lab.signed(signer, server, age = 5)
		val made = lab.day(-1)
		val hour = 1.hours.inWholeMilliseconds

		listOf(-hour, 0, hour).forEach { apart ->
			withClue("$apart ms apart") {
				val source = lab.timestampsBy(server, made, signedAt = Date(made.time + apart))

				val report = lab.validate(lab.timestamped(document, source, alone = true), signers to ANY, servers to ANY)

				report.timestamps.map { it.indication } shouldBe listOf(ValidationIndication.TOTAL_PASSED)
			}
		}
	}
})

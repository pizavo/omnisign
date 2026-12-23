package cz.pizavo.omnisign.ades.policy

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker
import cz.pizavo.omnisign.domain.service.AlgorithmStatus
import cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard
import eu.europa.esig.dss.enumerations.DigestAlgorithm
import eu.europa.esig.dss.validation.policy.CryptographicSuiteUtils
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlinx.datetime.todayIn
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import java.util.TimeZone as JavaTimeZone

/**
 * Verifies that the pre-signing check lets a hash algorithm expire at the very moment DSS does when
 * it validates the signature: at 00:00 UTC of the expiration date, wherever the user is.
 *
 * The check and the validation read the same date, so a signature the one lets through on the
 * expiration day would be reported by the other as made with an expired algorithm.
 */
class AlgorithmExpirationMomentTest : FunSpec({

	val checker = AlgorithmExpirationChecker()
	val guard = TimestampHashAlgorithmGuard(checker)

	/** Constraints under which SHA-256 expires on [date], and an expired algorithm is refused. */
	fun expiringOn(date: LocalDate) = AlgorithmConstraintsConfig(
		expirationLevel = AlgorithmConstraintLevel.FAIL,
		expirationLevelAfterUpdate = AlgorithmConstraintLevel.FAIL,
		expirationDateOverrides = mapOf("SHA256" to date.toString()),
	)

	/** A configuration under [expiringOn] [date] whose timestamp server digests with SHA-256. */
	fun timestampingUntil(date: LocalDate): ResolvedConfig = ResolvedConfig.resolve(
		global = GlobalConfig(
			timestampServer = TimestampServerConfig(
				url = "https://tsa.example/tsr",
				hashAlgorithm = HashAlgorithm.SHA256,
			),
			validation = ValidationConfig(algorithmConstraints = expiringOn(date)),
		),
		profile = null,
		operationOverrides = null,
	).shouldBeRight()

	test("the check calls an algorithm expired from the same moment as DSS, 00:00 UTC of its date") {
		val date = LocalDate(2030, 6, 15)
		val expiry = date.atStartOfDayIn(TimeZone.UTC)
		val suite = AdESPolicy().cryptographicSuite(expiringOn(date)).shouldNotBeNull()
		val moments = mapOf(
			expiry - 1.days to true,
			expiry - 1.milliseconds to true,
			expiry to false,
			expiry + 1.days to false,
		)

		for ((moment, reliable) in moments) {
			withClue(moment) {
				CryptographicSuiteUtils.isDigestAlgorithmReliableAtTime(
					suite, DigestAlgorithm.SHA256, Date(moment.toEpochMilliseconds()),
				) shouldBe reliable
				val status = checker.check(
					HashAlgorithm.SHA256, expiringOn(date), moment.toLocalDateTime(TimeZone.UTC).date,
				)
				status shouldBe if (reliable) AlgorithmStatus.VALID else AlgorithmStatus.EXPIRED_FAIL
			}
		}
	}

	test("the check and the timestamp guard count today in UTC, whatever the system's time zone") {
		val today = Clock.System.todayIn(TimeZone.UTC)
		val tomorrow = today + DatePeriod(days = 1)
		val original = JavaTimeZone.getDefault()
		try {
			for (zone in listOf("GMT-12:00", "GMT+14:00")) {
				JavaTimeZone.setDefault(JavaTimeZone.getTimeZone(zone))
				withClue(zone) {
					checker.check(HashAlgorithm.SHA256, expiringOn(today)) shouldBe AlgorithmStatus.EXPIRED_FAIL
					checker.check(HashAlgorithm.SHA256, expiringOn(tomorrow)) shouldBe AlgorithmStatus.VALID
					guard.refusal(timestampingUntil(today), mutableListOf()).shouldNotBeNull()
					guard.refusal(timestampingUntil(tomorrow), mutableListOf()).shouldBeNull()
				}
			}
		} finally {
			JavaTimeZone.setDefault(original)
		}
	}
})

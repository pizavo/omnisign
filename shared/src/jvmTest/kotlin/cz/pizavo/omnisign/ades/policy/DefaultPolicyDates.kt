package cz.pizavo.omnisign.ades.policy

import io.kotest.matchers.nulls.shouldNotBeNull
import kotlinx.datetime.LocalDate

/**
 * The dates that the default ETSI validation policy of the DSS release in use holds, read from its text.
 *
 * DSS moves some of them with a release. A spec about what happens around such a date takes it from here, and so holds
 * whichever day it is. [AdESPolicyTest] names the days that keys expire on, and [AlgorithmPolicySnapshotTest] checks
 * what OmniSign has copied from the policy.
 */
class DefaultPolicyDates {

	private val table = AdESPolicy::class.java.getResource("/policy/constraint.xml").shouldNotBeNull().readText()
		.substringAfter("<AlgoExpirationDate").substringBefore("</AlgoExpirationDate>")

	/** The day on which the policy was last updated. */
	val updateDate: LocalDate = dayAt(Regex("""UpdateDate="([^"]+)""""))

	/** The day on which 2048-bit keys of [algorithm] expire. The policy dates all of 1900 bits and more alike. */
	fun expiryOf2048Bits(algorithm: String = "RSA"): LocalDate =
		dayAt(Regex("""Date="([^"]+)" Size="1900">${Regex.escape(algorithm)}<"""))

	/** The one day that [place] finds in the table. */
	private fun dayAt(place: Regex): LocalDate = LocalDate.parse(place.findAll(table).single().groupValues[1])
}

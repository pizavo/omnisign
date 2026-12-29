package cz.pizavo.omnisign.domain.model.config

import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig.Companion.DEFAULT
import cz.pizavo.omnisign.domain.model.config.enums.AlgorithmConstraintLevel
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import kotlinx.datetime.LocalDate
import kotlinx.serialization.Serializable

/**
 * Configuration for cryptographic algorithm constraint enforcement during signing
 * pre-checks and validation.
 *
 * **Null means inherit.** All severity fields are nullable so that a profile or
 * operation override can set only the fields it cares about and let the rest fall
 * through to the layer below (operation → profile → global). A severity no layer sets stays
 * unset in [ResolvedConfig], which leaves the validation policy's own level in force.
 * This mirrors how every other profile-overridable field works in the config model.
 *
 * **Defaults**
 *
 * [DEFAULT] holds the canonical built-in values matching the default ETSI validation policy of
 * DSS 6.5.2. The pre-signing check reads a severity no layer sets as the one in [DEFAULT], the CLI
 * shows it as the default, and the desktop app compares the stored severities with it. Resolution does
 * not fill it in, so that a custom validation policy file keeps the levels it sets.
 *
 * **Signing pre-check vs. validation**
 *
 * These constraints serve two independent purposes:
 * - **Pre-signing** — [cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker]
 *   judges the hash algorithm by the *resolved* config in `commonMain`, before any DSS call is made.
 *   `SigningKeyExpirationChecker` in `jvmMain` judges the type and size of the signing key once the
 *   certificate is known, by the suite `AdESPolicy` builds from the default policy and this config.
 *   Neither reads the dates of a custom validation policy file.
 * - **Validation (JVM)** — `AdESPolicy` patches the DSS `ValidationPolicy` JAXB
 *   object so DSS uses the same dates and levels when evaluating existing signatures.
 *
 * **Policy update date**
 *
 * A validation policy says when its list of expiration dates was last updated, and that date tells
 * which of the two levels judges an expired algorithm. Only the operator of a server puts another one
 * in its place, with the [policyUpdateDate] of `signing.yml`. No setting of the CLI or the desktop app
 * changes it, and one that an earlier version of them stored is left out of every configuration they
 * read or import ([AppConfig.withoutPolicyUpdateDates]). When [policyUpdateDate] is null, the date of
 * the layer below applies. When no layer has one, validation keeps the validation policy's own date,
 * and the pre-signing check uses the DSS built-in default
 * ([cz.pizavo.omnisign.domain.service.AlgorithmExpirationChecker.DEFAULT_UPDATE_DATE]).
 *
 * **Dates**
 *
 * Every date here is an ISO-8601 calendar date in the form `YYYY-MM-DD`, as
 * [algorithmConstraintDate] reads it. The validation policy and the pre-signing check pass over a
 * date in any other form and keep the date they would use without it, and the CLI, an import and
 * the server's `signing.yml` refuse one, as [invalidDate] finds it.
 *
 * @property expirationLevel Severity when an algorithm expired **before or on** the policy update
 *   date.  Null means inherit from the layer below, and in the bottom layer the validation policy's
 *   own level.
 * @property expirationLevelAfterUpdate Severity when an algorithm expired **after** the policy update
 *   date.  Null means inherit from the layer below, and in the bottom layer the validation policy's
 *   own level.
 * @property policyUpdateDate ISO-8601 date that the operator of a server sets in place of the
 *   validation policy's own update date.  Null means inherit from the layer below, and in the bottom
 *   layer the default described under "Policy update date".
 * @property expirationDateOverrides Per-algorithm expiration date overrides, from a key to an
 *   ISO-8601 date. The key is an algorithm name, or `NAME:SIZE` for one key-size entry of an
 *   algorithm the validation policy dates by key size, such as `RSA:1900`. A bare name of such an
 *   algorithm only moves its dates earlier; `AdESPolicy` describes how the entries combine. They
 *   reach validation and the checks made before signing alike. Such a date only replaces the
 *   policy's: once it has passed, the level above that it falls under judges the algorithm, and no
 *   other algorithm is judged differently for it. A [HashAlgorithm] may be named by
 *   its constant or by the name the validation policy gives it, `SHA3_256` or `SHA3-256`, as
 *   [withPolicyAlgorithmNames] describes. Merged additively across layers during resolution.
 */
@Serializable
data class AlgorithmConstraintsConfig(
	val expirationLevel: AlgorithmConstraintLevel? = null,
	val expirationLevelAfterUpdate: AlgorithmConstraintLevel? = null,
	val policyUpdateDate: String? = null,
	val expirationDateOverrides: Map<String, String> = emptyMap()
) {
	/**
	 * Return a copy of this config whose [expirationDateOverrides] name every [HashAlgorithm] by the
	 * name the validation policy gives it, its [HashAlgorithm.dssName], also where a key names it by
	 * its constant: `SHA3_256` becomes `SHA3-256`. The two differ only for the SHA-3 algorithms. DSS
	 * reads an entry of the policy only by its own name, so the pre-signing check and the validation
	 * policy both read the overrides through this, and find the same date whichever spelling the
	 * configuration uses. Where both spellings of one algorithm are keys, the one listed later counts.
	 * Every other key is kept as it is.
	 */
	fun withPolicyAlgorithmNames(): AlgorithmConstraintsConfig =
		copy(expirationDateOverrides = expirationDateOverrides.mapKeys { (key, _) ->
			HashAlgorithm.entries.firstOrNull { it.name == key }?.dssName ?: key
		})
	
	companion object {
		/**
		 * Canonical built-in defaults matching the behaviour of the DSS 6.5.2 default ETSI policy.
		 *
		 * Used by the pre-signing check for a severity no configuration layer sets, and as the
		 * reference for displaying "default" vs "overridden" in the UI. Resolution leaves such a
		 * severity unset, so that a custom validation policy file keeps its own.
		 */
		val DEFAULT = AlgorithmConstraintsConfig(
			expirationLevel = AlgorithmConstraintLevel.FAIL,
			expirationLevelAfterUpdate = AlgorithmConstraintLevel.WARN,
			policyUpdateDate = null,
			expirationDateOverrides = emptyMap()
		)
	}
}

/**
 * The shape of a date [algorithmConstraintDate] reads: a four-digit year, a two-digit month and a
 * two-digit day, joined by hyphens. ISO-8601 alone would also let in a year with a sign and more
 * than four digits.
 */
private val ALGORITHM_CONSTRAINT_DATE_SHAPE = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

/**
 * The date [text] names when it is an ISO-8601 calendar date in the form `YYYY-MM-DD`, such as
 * `2027-12-31`, the form every date of an [AlgorithmConstraintsConfig] takes, or `null` when it is
 * not one, including when it has that shape but names no day of the calendar, such as `2027-02-30`.
 *
 * DSS would read a date its validation policy cannot parse as no expiry at all, so the validation
 * policy and the pre-signing check pass over a date this cannot read rather than hand it on.
 */
fun algorithmConstraintDate(text: String): LocalDate? =
	if (ALGORITHM_CONSTRAINT_DATE_SHAPE.matches(text)) LocalDate.Formats.ISO.parseOrNull(text) else null

/**
 * The first date of these constraints that [algorithmConstraintDate] cannot read, or `null` when
 * every one reads: the field that holds it, named as a configuration file names it,
 * `policyUpdateDate` or `expirationDateOverrides.<key>` for an override, paired with the text it
 * holds.
 */
fun AlgorithmConstraintsConfig.invalidDate(): Pair<String, String>? {
	policyUpdateDate?.let { if (algorithmConstraintDate(it) == null) return "policyUpdateDate" to it }
	return expirationDateOverrides.entries.firstOrNull { algorithmConstraintDate(it.value) == null }
		?.let { "expirationDateOverrides.${it.key}" to it.value }
}

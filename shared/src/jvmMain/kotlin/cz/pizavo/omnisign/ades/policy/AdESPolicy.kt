package cz.pizavo.omnisign.ades.policy

import cz.pizavo.omnisign.data.util.toKotlinInstant
import cz.pizavo.omnisign.domain.model.config.AlgorithmConstraintsConfig
import cz.pizavo.omnisign.domain.model.config.ExpiringAlgorithm
import cz.pizavo.omnisign.domain.model.config.algorithmConstraintDate
import cz.pizavo.omnisign.domain.model.config.enums.EncryptionAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.HashAlgorithm
import cz.pizavo.omnisign.domain.model.config.enums.toDss
import cz.pizavo.omnisign.domain.model.text.shownInMessage
import eu.europa.esig.dss.enumerations.Context
import eu.europa.esig.dss.enumerations.EncryptionAlgorithm as DssEncryptionAlgorithm
import eu.europa.esig.dss.model.policy.CryptographicSuite
import eu.europa.esig.dss.model.policy.ValidationPolicy
import eu.europa.esig.dss.policy.EtsiValidationPolicy
import eu.europa.esig.dss.policy.EtsiValidationPolicyFactory
import eu.europa.esig.dss.policy.ValidationPolicyFacade
import eu.europa.esig.dss.policy.jaxb.Algo
import eu.europa.esig.dss.policy.jaxb.AlgoExpirationDate
import eu.europa.esig.dss.policy.jaxb.CryptographicConstraint
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone as KotlinTimeZone
import kotlinx.datetime.toLocalDateTime
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.TimeZone
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

private val logger = KotlinLogging.logger {}

/**
 * Loads and optionally customizes a DSS [ValidationPolicy].
 *
 * When [AlgorithmConstraintsConfig] is supplied every expiration table
 * (`AlgoExpirationDate`) of the loaded ETSI policy is patched in-place so the caller-supplied
 * severity levels, optional update-date override, and per-algorithm date overrides are
 * applied before validation.
 *
 * When disabled algorithm sets are supplied, the matching entries are removed from
 * every `AcceptableDigestAlgo` and `AcceptableEncryptionAlgo` list in the JAXB
 * policy tree so that DSS itself reports them as non-compliant during validation.
 */
open class AdESPolicy {
	
	/**
	 * Load a [ValidationPolicy] from [policyFile], or the DSS built-in ETSI default when it is
	 * null, apply [algorithmConstraints] on top, and strip any [disabledHashAlgorithms] /
	 * [disabledEncryptionAlgorithms] from every `AcceptableDigestAlgo` / `AcceptableEncryptionAlgo`
	 * section of the policy.
	 *
	 * A [policyFile] is never replaced by the default: one that does not exist, cannot be read or
	 * holds no validation policy throws, so that nothing is validated under a policy nobody chose.
	 * The file is read through a stream closed before this returns: DSS's own reading of a file
	 * leaves the parser's stream open until it is collected, which on Windows keeps the file locked.
	 */
	open fun load(
		policyFile: File?,
		algorithmConstraints: AlgorithmConstraintsConfig? = null,
		disabledHashAlgorithms: Set<HashAlgorithm> = emptySet(),
		disabledEncryptionAlgorithms: Set<EncryptionAlgorithm> = emptySet(),
	): ValidationPolicy {
		val facade = ValidationPolicyFacade.newFacade()
		val policy = if (policyFile != null) {
			policyFile.inputStream().use { facade.getValidationPolicy(it) }
		} else {
			EtsiValidationPolicyFactory().loadDefaultValidationPolicy()
		}
		if (algorithmConstraints != null) {
			applyAlgorithmConstraints(policy, algorithmConstraints)
		}
		if (disabledHashAlgorithms.isNotEmpty() || disabledEncryptionAlgorithms.isNotEmpty()) {
			removeDisabledAlgorithms(policy, disabledHashAlgorithms, disabledEncryptionAlgorithms)
		}
		return policy
	}

	/**
	 * Build the [CryptographicSuite] DSS applies to what [context] names — loading a policy as [load]
	 * does, with [algorithmConstraints] patched in — so callers can query algorithm acceptability and
	 * expiration dates (e.g. to decide whether a timestamp's algorithms have aged out and the
	 * document needs archival renewal, or whether a key is still good enough to sign with). The
	 * default policy holds timestamps to the same algorithms as signatures; a custom one may not.
	 *
	 * @param algorithmConstraints Optional overrides to apply; when null the policy's own
	 *   cryptographic schedule is used as-is.
	 * @param policyFile The custom policy to load, or null for the default one.
	 * @param context What the algorithms are used for: [Context.TIMESTAMP] or [Context.SIGNATURE].
	 * @return the cryptographic suite of [context], or null when the loaded policy does not expose one.
	 */
	open fun cryptographicSuite(
		algorithmConstraints: AlgorithmConstraintsConfig? = null,
		policyFile: File? = null,
		context: Context = Context.TIMESTAMP,
	): CryptographicSuite? {
		val policy = load(policyFile = policyFile, algorithmConstraints = algorithmConstraints)
		if (policy !is EtsiValidationPolicy) return null
		return runCatching { policy.getSignatureCryptographicConstraint(context) }.getOrNull()
	}

	/**
	 * The algorithms that the policy in [policyFile], or the default one when it is null, accepts until a date after
	 * its own update date, in the order it lists them, with nothing the user has set mixed in.
	 *
	 * They come from the table DSS judges signatures by: that of the `Cryptographic` section the policy gives
	 * signatures of their own, where that has one, and otherwise the main one. A policy without either has none. An
	 * entry without a date, or with one the policy's date format cannot read, never expires, as DSS reads it, and is
	 * left out. For a policy that does not say when it was updated, [now] stands in for that date: DSS then judges
	 * every expired algorithm alike, so the ones a later date can help are those that are still to expire.
	 */
	open fun expiringAlgorithms(policyFile: File? = null, now: Instant = Clock.System.now()): List<ExpiringAlgorithm> {
		val policy = load(policyFile) as? EtsiValidationPolicy ?: return emptyList()
		val expirations = policy.signatureConstraints?.basicSignatureConstraints?.cryptographic?.algoExpirationDate
			?: policy.cryptographic?.algoExpirationDate
			?: return emptyList()
		val format = dssDateFormat(expirations)
		val issued = format.parseOrNull(expirations.updateDate)?.toKotlinInstant() ?: now
		return expirations.algos.mapNotNull { algo ->
			format.parseOrNull(algo.date)?.toKotlinInstant()?.takeIf { it > issued }?.let { expiry ->
				ExpiringAlgorithm(algo.value, algo.size, expiry.dayInUtc(), latestDate(algo, expirations.algos, format))
			}
		}
	}

	/** The [ExpiringAlgorithm.latestDate] of [algo], one of [algos], whose dates are written in [format]. */
	private fun latestDate(algo: Algo, algos: List<Algo>, format: SimpleDateFormat): LocalDate? {
		val sized = algos.filter { it.size != null && it.isFor(algo.value) }
		val limit = when (val size = algo.size) {
			null -> algo.takeIf { sized.isNotEmpty() }
			else -> sized.filter { it.size > size }.minByOrNull { it.size }
		}
		return format.parseOrNull(limit?.date)?.toKotlinInstant()?.dayInUtc()
	}

	/** The day in UTC that this instant falls on, as DSS reads the dates of a policy in UTC. */
	private fun Instant.dayInUtc(): LocalDate = toLocalDateTime(KotlinTimeZone.UTC).date
	
	/**
	 * Write what [config] sets into every algorithm expiration table of [policy].
	 *
	 * DSS judges signatures, timestamps, revocation data, evidence records and the certificates of each
	 * by the table in the policy's main `Cryptographic` section, except where the policy file gives one
	 * of them a `Cryptographic` section with an `AlgoExpirationDate` of its own: DSS then reads only that
	 * one there. What the user sets is meant for all of them, so it goes into each of these tables. A
	 * section without a table of its own is left without one, so it goes on reading the one it inherits.
	 *
	 * A level or an update date [config] leaves unset is not written, so each table keeps its own: one in
	 * a custom policy file what the file sets, and the default ETSI policy the levels in
	 * [AlgorithmConstraintsConfig.DEFAULT]. The dates go into DSS's own tables, so that its validation
	 * honours the same ones as the pre-signing check. The overrides name each hash algorithm the way the
	 * policy does ([AlgorithmConstraintsConfig.withPolicyAlgorithmNames]), since DSS reads an `Algo`
	 * entry only by its own name. How each override reaches the `Algo` entries is described at
	 * [applyPerAlgorithmDateOverrides].
	 *
	 * Each date is written in the table's own date format, as [policyDate] describes, since DSS
	 * reads a date that format cannot parse as no date at all: an override would then leave its
	 * algorithm with no expiry, accepted for good. A date [policyDate] cannot write, one that is not in
	 * the form `YYYY-MM-DD` above all, is left out, so the table keeps its own, as the pre-signing check
	 * keeps the default. A warning in the log says so, once however many tables leave the date out.
	 */
	private fun applyAlgorithmConstraints(
		policy: ValidationPolicy,
		config: AlgorithmConstraintsConfig
	) {
		if (policy !is EtsiValidationPolicy) return
		
		val overrides = config.withPolicyAlgorithmNames().expirationDateOverrides
		val ignored = mutableSetOf<String>()
		
		collectJaxbCryptographicConstraints(policy).mapNotNull { it.algoExpirationDate }.forEach { expirations ->
			config.expirationLevel?.let { expirations.level = it.toDss() }
			config.expirationLevelAfterUpdate?.let { expirations.levelAfterUpdate = it.toDss() }
			val format by lazy { dssDateFormat(expirations) }
			
			config.policyUpdateDate?.let { text ->
				val date = policyDate(text, format)
				if (date != null) {
					expirations.updateDate = date
				} else {
					ignored += "Ignoring the policy update date '${shownInMessage(text)}': it is not a date in " +
						"the form YYYY-MM-DD, or the validation policy's date format cannot hold it"
				}
			}
			
			if (overrides.isNotEmpty()) {
				ignored += applyPerAlgorithmDateOverrides(expirations, overrides, format)
			}
		}
		
		ignored.forEach { logger.warn { it } }
	}
	
	/**
	 * [text], a date in the form `YYYY-MM-DD` as [algorithmConstraintDate] reads it, written in
	 * [format], the date format DSS reads the policy's dates with: midnight UTC of that day, which
	 * is what DSS reads back. It is `null` when [text] is not such a date, and when [format] does not
	 * read what it writes back as that midnight, since DSS would then read another day or no date at
	 * all: a policy whose `Format` is empty reads no date, and one whose `Format` is `yyyy` would
	 * write `2027-12-31` as `2027`, which reads as the first day of 2027.
	 */
	private fun policyDate(text: String, format: SimpleDateFormat): String? {
		val day = algorithmConstraintDate(text) ?: return null
		val midnight = Date(day.toEpochDays().days.inWholeMilliseconds)
		val written = format.format(midnight)
		return written.takeIf { format.parseOrNull(it) == midnight }
	}
	
	/**
	 * Apply [overrides] to the `Algo` entries of [expirations]. Their list is the live JAXB one,
	 * backed by JAXB's lazy-init `ArrayList`, so the changes reach the DSS policy evaluation.
	 *
	 * DSS grades an encryption algorithm by key size: an entry with a `Size` applies to every key
	 * of at least that size, and a key stays acceptable until the latest date among the entries
	 * that apply to it. An override key therefore takes one of two forms:
	 * - `NAME:SIZE`, such as `RSA:1900`, sets the date of that size tier, adding the tier when
	 *   the policy has none.
	 * - `NAME` sets the date of an algorithm the policy does not grade by size, such as a hash
	 *   algorithm, adding the algorithm when the policy lacks it. For an algorithm graded by size
	 *   it only caps every tier: a tier dated later, or not dated at all, takes the date, and no
	 *   tier's date moves later. Setting one tier instead would carry its date to every larger key,
	 *   accepting weak keys again or leaving strong ones untouched.
	 *
	 * The `NAME:SIZE` keys are applied first, so a cap also bounds the tiers they set or add,
	 * whatever order [overrides] lists them in.
	 *
	 * A name finds the entries DSS reads as the same algorithm ([isFor]), so `PLAIN_ECDSA` and `EC`
	 * find the `PLAIN-ECDSA` and `ECDSA` tiers, and an added entry takes DSS's own spelling
	 * ([policySpelling]). Matching the spelling alone would add an entry without a `Size` for such a
	 * name, and DSS applies that entry to keys of every size.
	 *
	 * Every date is written in [format], the table's date format, as [policyDate] describes. An
	 * override whose date [policyDate] cannot write, one that is not in the form `YYYY-MM-DD` above
	 * all, is skipped, since DSS would read a date it cannot parse as no expiry at all, and so is a
	 * `NAME:SIZE` key whose size is not a positive number.
	 *
	 * @return A warning for each override skipped for its date.
	 */
	private fun applyPerAlgorithmDateOverrides(
		expirations: AlgoExpirationDate,
		overrides: Map<String, String>,
		format: SimpleDateFormat,
	): List<String> {
		val algos = expirations.algos
		val ignored = mutableListOf<String>()
		val readable = overrides.mapNotNull { (key, text) ->
			val date = policyDate(text, format)
			if (date == null) {
				ignored += "Ignoring the expiration date override of ${shownInMessage(key)}, " +
					"'${shownInMessage(text)}': it is not a date in the form YYYY-MM-DD, or the validation " +
					"policy's date format cannot hold it"
			}
			date?.let { key to it }
		}
		val (sized, named) = readable.partition { ':' in it.first }
		sized.forEach { (key, date) ->
			key.substringAfter(':').toIntOrNull()?.takeIf { it > 0 }?.let { size ->
				setExpirationDate(algos, key.substringBefore(':'), size, date)
			}
		}
		named.forEach { (name, date) ->
			val entries = algos.filter { it.isFor(name) }
			if (entries.any { it.size != null }) {
				capExpirationDates(entries, date, format)
			} else {
				setExpirationDate(algos, name, null, date)
			}
		}
		return ignored
	}
	
	/**
	 * Set the date of the entry in [algos] for the algorithm [name] with key size [size], `null` for
	 * an entry without one, adding the entry when the list has none.
	 */
	private fun setExpirationDate(algos: MutableList<Algo>, name: String, size: Int?, date: String) {
		val existing = algos.find { it.isFor(name) && it.size == size }
		if (existing != null) {
			existing.date = date
		} else {
			algos += Algo().also { it.value = policySpelling(name); it.size = size; it.date = date }
		}
	}
	
	/**
	 * Whether this entry is for the algorithm [name] stands for, as DSS reads both. An encryption
	 * algorithm matches under every spelling DSS reads as that algorithm, such as `PLAIN-ECDSA` and
	 * `PLAIN_ECDSA`, or `ECDSA` and `EC`. Any other name, a digest algorithm's included, matches only
	 * as spelled, which is the one spelling DSS reads it by.
	 */
	private fun Algo.isFor(name: String): Boolean {
		val algorithm = dssEncryptionAlgorithm(name) ?: return value == name
		return value?.let { dssEncryptionAlgorithm(it) } == algorithm
	}
	
	/**
	 * The spelling an entry added for [name] takes: DSS's own name for the encryption algorithm
	 * [name] stands for, the one the bundled policy writes, or [name] itself for any other name.
	 */
	private fun policySpelling(name: String): String = dssEncryptionAlgorithm(name)?.getName() ?: name
	
	/** The encryption algorithm DSS reads [name] as, or `null` when DSS reads it as none. */
	private fun dssEncryptionAlgorithm(name: String): DssEncryptionAlgorithm? =
		runCatching { DssEncryptionAlgorithm.forName(name) }.getOrNull()
	
	/**
	 * Give [date], which [policyDate] wrote in [format] so that [format] reads it back as its day, to
	 * every entry in [entries] that ends after it or never ends, so no entry ends later than [date].
	 * Dates are compared as DSS reads them, through [format]; an entry whose date [format] cannot read
	 * never ends, as DSS reads it.
	 */
	private fun capExpirationDates(entries: List<Algo>, date: String, format: SimpleDateFormat) {
		val cap = format.parse(date)
		entries.forEach { algo ->
			val current = format.parseOrNull(algo.date)
			if (current == null || current.after(cap)) algo.date = date
		}
	}
	
	/**
	 * The date format DSS reads the dates of [expirations] with: the policy's own `Format`, or
	 * [DSS_DEFAULT_DATE_FORMAT] without one, in UTC, as in DSS's `CryptographicConstraintWrapper`.
	 * It is a [SimpleDateFormat] because that is what DSS parses these dates with.
	 */
	private fun dssDateFormat(expirations: AlgoExpirationDate): SimpleDateFormat =
		SimpleDateFormat(expirations.format ?: DSS_DEFAULT_DATE_FORMAT).apply {
			timeZone = TimeZone.getTimeZone("UTC")
		}
	
	/**
	 * Parse [value] the way DSS does, or return `null` when it is absent or unreadable, which DSS
	 * treats as no expiry.
	 */
	private fun SimpleDateFormat.parseOrNull(value: String?): Date? =
		value?.let { runCatching { parse(it) }.getOrNull() }
	
	/**
	 * Remove disabled hash and encryption algorithms from the JAXB `AcceptableDigestAlgo`
	 * and `AcceptableEncryptionAlgo` lists across the entire policy tree.
	 *
	 * DSS resolves accepted algorithms hierarchically (context-specific overrides the
	 * global `Cryptographic` section), so this method collects every reachable JAXB
	 * [CryptographicConstraint] and strips disabled entries from all of them.
	 *
	 * An entry is stripped under every name DSS reads as the disabled algorithm ([isFor]): a policy
	 * spells EdDSA `EdDSA` where [EncryptionAlgorithm.EDDSA] is named `EDDSA`, and may list ECDSA as
	 * `EC`. DSS reads a digest algorithm by one spelling only, the one [HashAlgorithm.dssName] gives.
	 */
	private fun removeDisabledAlgorithms(
		policy: ValidationPolicy,
		disabledHash: Set<HashAlgorithm>,
		disabledEncryption: Set<EncryptionAlgorithm>,
	) {
		if (policy !is EtsiValidationPolicy) return
		
		val disabledDigestNames = disabledHash.map { it.dssName }.toSet()
		val disabledEncryptionNames = disabledEncryption.map { it.dssName }.toSet()
		
		collectJaxbCryptographicConstraints(policy).forEach { constraint ->
			if (disabledDigestNames.isNotEmpty()) {
				constraint.acceptableDigestAlgo?.algos?.removeAll { it.value in disabledDigestNames }
			}
			if (disabledEncryptionNames.isNotEmpty()) {
				constraint.acceptableEncryptionAlgo?.algos?.removeAll { algo ->
					disabledEncryptionNames.any { algo.isFor(it) }
				}
			}
		}
	}
	
	/**
	 * Collect every non-null JAXB [CryptographicConstraint] reachable from the policy.
	 *
	 * Covers:
	 * - Global `Cryptographic` section
	 * - Signature / CounterSignature → BasicSignatureConstraints → CryptographicConstraint
	 * - Signature / CounterSignature → BasicSignatureConstraints → SigningCertificate → CryptographicConstraint
	 * - Signature / CounterSignature → BasicSignatureConstraints → CACertificate → CryptographicConstraint
	 * - Timestamp → BasicSignatureConstraints (and its nested cert constraints)
	 * - Revocation → BasicSignatureConstraints (and its nested cert constraints)
	 * - EvidenceRecord → BasicSignatureConstraints (and its nested cert constraints)
	 */
	private fun collectJaxbCryptographicConstraints(policy: EtsiValidationPolicy): List<CryptographicConstraint> {
		val result = mutableListOf<CryptographicConstraint>()
		
		policy.cryptographic?.let { result += it }
		
		/** Add the constraints of [basic] and of its signing and CA certificates, those it has. */
		fun addFromBasicConstraints(basic: eu.europa.esig.dss.policy.jaxb.BasicSignatureConstraints?) {
			basic?.cryptographic?.let { result += it }
			basic?.signingCertificate?.cryptographic?.let { result += it }
			basic?.caCertificate?.cryptographic?.let { result += it }
		}
		
		addFromBasicConstraints(policy.signatureConstraints?.basicSignatureConstraints)
		addFromBasicConstraints(policy.counterSignatureConstraints?.basicSignatureConstraints)
		addFromBasicConstraints(policy.timestampConstraints?.basicSignatureConstraints)
		addFromBasicConstraints(policy.revocationConstraints?.basicSignatureConstraints)
		policy.evidenceRecordConstraints?.cryptographic?.let { result += it }
		
		return result
	}
	
	private companion object {
		/** The date format DSS reads an `AlgoExpirationDate` with when the policy names none. */
		const val DSS_DEFAULT_DATE_FORMAT = "yyyy-MM-dd"
	}
}

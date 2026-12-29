package cz.pizavo.omnisign.data.repository

import cz.pizavo.omnisign.domain.model.result.AnnotatedWarning
import cz.pizavo.omnisign.domain.model.text.LocalizableText
import cz.pizavo.omnisign.domain.model.text.MessageKey
import kotlin.time.Instant


/**
 * Translates raw DSS warning messages (from [CollectingStatusAlert] and [DssLogCapture])
 * into grouped, user-friendly summaries.
 *
 * DSS produces highly technical diagnostics containing certificate hashes, Base64 blobs,
 * and ASN.1 error details. This class classifies each raw message into a
 * [WarningCategory], groups them, and emits one human-readable sentence per category.
 * Messages that do not match any known pattern are kept verbatim, so no information is
 * silently lost. The few that nobody can do anything about get no summary and are among the
 * raw warnings only, as they are in the log.
 *
 * The [sanitize] entry point returns a [SanitizedWarnings] bundle containing both the
 * user-friendly summaries (for display) and the original raw list (for JSON / verbose
 * output).
 */
class DssWarningSanitizer {
	
	/**
	 * Classify and group [rawWarnings] into user-friendly summary lines.
	 *
	 * Each raw message is matched against known DSS warning patterns and placed into a
	 * [WarningCategory] bucket. A compound status, which names several objects, is matched one
	 * object at a time, so one status can feed several buckets. Categories are emitted in enum
	 * declaration order, one summary line per bucket, followed by one line for each certificate whose issuer
	 * was not found (see [withoutIssuer]), by the caller's [ownWarnings] and then by any unmatched messages
	 * verbatim.
	 * When only some objects of a compound status match, each of the others is kept as the
	 * status's base message followed by that object's own entry.
	 *
	 * Categories listed in [suppressedCategories] are still classified (and appear in the
	 * returned [SanitizedWarnings.categories] set and [SanitizedWarnings.raw] list) but
	 * are **excluded** from [SanitizedWarnings.annotatedSummaries] and from
	 * [SanitizedWarnings.hasRevocationWarnings]. This allows callers to silence
	 * context-dependent noise (e.g. [WarningCategory.REVOCATION_NOT_FOUND] for a signature that
	 * reached its level, as the PAdES extension process embeds revocation data even when the
	 * verifier's pre-extension check fires a warning).
	 *
	 * @param rawWarnings Raw warning strings from [CollectingStatusAlert] and [DssLogCapture].
	 * @param certIdNames Optional mapping from DSS certificate/timestamp identifier to a
	 *   human-readable name (e.g. subject CN). When present, matching entries are propagated
	 *   to [AnnotatedWarning.idNames] so the UI can display friendly names alongside IDs.
	 * @param suppressedCategories Categories whose warnings are classified but not emitted
	 *   in the user-facing [SanitizedWarnings.annotatedSummaries].
	 * @param findings Conditions the caller established itself rather than read from DSS, with the
	 *   identifiers of the objects they concern. They are merged into the same buckets as the
	 *   classified messages, so a condition DSS does not always report produces the same single
	 *   summary whichever side noticed it. They add nothing to [SanitizedWarnings.raw].
	 * @param ownWarnings Warnings OmniSign words itself, such as the one about an expired hash
	 *   algorithm. Each becomes a summary as it is, never matched against a pattern, so that a
	 *   frontend can show it in its user's language, and its English comes before [rawWarnings] in
	 *   [SanitizedWarnings.raw]. When one names a signature that does not verify, what DSS logs of such a
	 *   signature is left out of the summaries.
	 * @param embeddedFor The identifiers of the certificates for which the finished document holds
	 *   revocation data that can be used. DSS says of a certificate that no revocation data was found
	 *   while it works, before it has looked for any or before it found some for another certificate that
	 *   covers this one too. What it says so of these certificates is left out, as it does not hold for
	 *   the document. So is that a download failed for one of them, unless the document lacks newer data
	 *   because of it (see [staleFor] and [obtainedFor]). Both stay in [SanitizedWarnings.raw].
	 * @param notRevoked The identifiers of the certificates for which the finished document holds revocation
	 *   data that DSS accepts, and none that says that they, or an authority above them, are revoked. DSS checks
	 *   the timestamps that a document has before it has looked for any data, too. It says then that the
	 *   certificate of a server is not known not to be revoked, just as it does of one that is revoked. What it
	 *   says so of these certificates is left out, as it does not hold for the document.
	 * @param staleFor The identifiers of the certificates for which the finished document holds no
	 *   revocation data as new as it should be: none was issued after every signature and timestamp the
	 *   certificate was used for. Only for one of these can a failed download be a loss when [embeddedFor]
	 *   holds it too. What DSS says of old data does not tell them all, so the caller has to; nothing is
	 *   reported about a certificate for being in this set.
	 * @param obtainedFor Gives those of the certificates it is handed for which this run obtained
	 *   revocation data, that is, for which the finished document holds some it did not hold before. It is
	 *   asked only about certificates of both [embeddedFor] and [staleFor] for which a download failed,
	 *   since telling it can take judging the document as it was. For a certificate it does not give, the
	 *   failed download is why the document holds old data only, and is reported.
	 * @param withoutIssuer Gives those of the certificates it is handed whose missing issuer is worth a
	 *   warning, by their identifiers. DSS logs that it found no issuer for a certificate, once for each
	 *   time it looks for one, for a trusted certificate too, whose issuer nobody needs (see
	 *   [holdersWithoutIssuer]). Each certificate it gives gets one warning, except one that
	 *   [WarningCategory.REVOCATION_UNTRUSTED_CHAIN] names already, as that says that its chain ends at no
	 *   trusted certificate. [SanitizedWarnings.withoutAuthority] tells of it all the same. It is not asked
	 *   when there is none to ask about, since telling the names can take parsing the document.
	 * @param concerns Whether to report on the object with the given DSS identifier, or, when that is
	 *   `null`, on what a message naming no object says. The count, the identifiers and the due time
	 *   of each summary then cover the reported objects alone, and a category left without any is not
	 *   reported at all. Every object is, unless the caller sorts one document's warnings by the
	 *   signature or timestamp they belong to, as [DssValidationRepository] does.
	 */
	fun sanitize(
		rawWarnings: List<String>,
		certIdNames: Map<String, String> = emptyMap(),
		suppressedCategories: Set<WarningCategory> = emptySet(),
		findings: Map<WarningCategory, Set<String>> = emptyMap(),
		ownWarnings: List<LocalizableText> = emptyList(),
		embeddedFor: Set<String> = emptySet(),
		notRevoked: Set<String> = emptySet(),
		staleFor: Set<String> = emptySet(),
		obtainedFor: (Set<String>) -> Set<String> = { emptySet() },
		withoutIssuer: (Set<String>) -> Map<String, IssuerlessCertificate> =
			{ ids -> ids.associateWith { IssuerlessCertificate(certIdNames[it] ?: it) } },
		concerns: (String?) -> Boolean = { true },
	): SanitizedWarnings {
		if (rawWarnings.isEmpty() && findings.isEmpty() && ownWarnings.isEmpty()) {
			return SanitizedWarnings(emptyList(), emptyList())
		}

		val buckets = mutableMapOf<WarningCategory, MutableMap<String, Instant?>>()
		val unmatched = mutableListOf<String>()
		val issuerNotFound = mutableSetOf<String>()
		val saysWhatIsBroken = ownWarnings.any { it.isAboutBrokenSignature() }
		val notRefreshed = certificatesNotRefreshed(rawWarnings, embeddedFor intersect staleFor, obtainedFor)

		for ((category, ids) in findings) {
			buckets.record(category, ids.ifEmpty { setOf(PLACEHOLDER_ID) }, due = null, concerns)
		}

		for (raw in rawWarnings) {
			if (saysWhatIsBroken && raw.startsWith(SIGNER_NOT_DETERMINED)) continue
			if (NOTHING_TO_DO.any { it.matches(raw) }) continue
			val texts = objectTexts(raw)
			val unclassified = mutableListOf<String>()
			for (text in texts) {
				val lacksIssuer = ISSUER_NOT_FOUND.find(text)?.groupValues?.get(1)
				if (lacksIssuer != null) {
					if (concerns(lacksIssuer)) issuerNotFound += lacksIssuer
					continue
				}
				val match = classify(text)
				if (match == null) {
					unclassified += text
					continue
				}
				val (category, ids) = match
				val affected = when {
					category == WarningCategory.REVOCATION_STATUS_UNKNOWN -> ids - notRevoked
					category !in NOTHING_FOUND_CATEGORIES -> ids
					isFailedDownload(text) -> ids - (embeddedFor - notRefreshed)
					else -> ids - embeddedFor
				}
				buckets.record(category, affected, extractNextUpdate(text), concerns)
			}
			if (concerns(null)) unmatched += if (unclassified.size == texts.size) listOf(raw) else unclassified
		}

		val annotated = mutableListOf<AnnotatedWarning>()
		for (category in WarningCategory.entries) {
			val dueDates = buckets[category] ?: continue
			if (category in suppressedCategories) continue
			val filteredIds = dueDates.keys.filter { it != PLACEHOLDER_ID }.sorted()
			val names = filteredIds
				.mapNotNull { id -> certIdNames[id]?.let { id to it } }
				.toMap()
			annotated += AnnotatedWarning(
				summary = category.toSummary(dueDates.keys, dueDates.values.filterNotNull().maxOrNull()),
				affectedIds = filteredIds,
				idNames = names,
			)
		}
		val issuerless = if (issuerNotFound.isEmpty()) emptyMap() else withoutIssuer(issuerNotFound)
		annotated += issuerWarnings(
			issuerless - buckets[WarningCategory.REVOCATION_UNTRUSTED_CHAIN]?.keys.orEmpty(),
		)
		ownWarnings.mapTo(annotated) { AnnotatedWarning(summary = it) }
		for (raw in unmatched) {
			annotated += AnnotatedWarning(summary = LocalizableText.Literal(raw))
		}
		
		return SanitizedWarnings(
			annotatedSummaries = annotated,
			raw = ownWarnings.map { it.english() } + rawWarnings,
			categories = buckets.keys.toSet(),
			suppressed = suppressedCategories,
			withoutAuthority = issuerless.filterValues { it.isWithoutAuthority }.mapValues { it.value.holder },
		)
	}
	
	/**
	 * Those of the certificates [withOldData], for which the finished document holds old revocation data
	 * only, that have no newer data because a download failed: a message of [rawWarnings] says that it did,
	 * and [obtainedFor] does not give the certificate.
	 */
	private fun certificatesNotRefreshed(
		rawWarnings: List<String>,
		withOldData: Set<String>,
		obtainedFor: (Set<String>) -> Set<String>,
	): Set<String> {
		val failed = rawWarnings.flatMap(::objectTexts).filter(::isFailedDownload)
			.flatMap { classify(it)?.second.orEmpty() }
		val inQuestion = withOldData intersect failed.toSet()
		return if (inQuestion.isEmpty()) emptySet() else inQuestion - obtainedFor(inQuestion)
	}

	/** One warning for each of the [certificates] DSS found no issuer for, which come by their identifiers. */
	private fun issuerWarnings(certificates: Map<String, IssuerlessCertificate>): List<AnnotatedWarning> =
		certificates.map { (id, certificate) ->
			AnnotatedWarning(
				summary = LocalizableText.of(MessageKey.WARNING_ISSUER_NOT_FOUND, certificate.holder),
				affectedIds = listOf(id),
				idNames = mapOf(id to certificate.holder),
			)
		}

	/** Whether [text] says that revocation data could not be downloaded, rather than that none was found. */
	private fun isFailedDownload(text: String): Boolean = FAILED_DOWNLOAD.any { it.containsMatchIn(text) }

	/**
	 * Put the objects of [ids] that [concerns] accepts into the bucket of [category], each with the
	 * latest time by which newer revocation data is [due] for it, or `null` while no message gave one.
	 * No bucket is made for a category none of whose objects are accepted.
	 */
	private fun MutableMap<WarningCategory, MutableMap<String, Instant?>>.record(
		category: WarningCategory,
		ids: Set<String>,
		due: Instant?,
		concerns: (String?) -> Boolean,
	) {
		val accepted = ids.filter { id -> concerns(id.takeUnless { it == PLACEHOLDER_ID }) }
		if (accepted.isEmpty()) return
		val dueDates = getOrPut(category) { mutableMapOf() }
		for (id in accepted) dueDates[id] = listOfNotNull(dueDates[id], due).maxOrNull()
	}

	/**
	 * The texts [classify] is given for [message]: one per object a compound status names, or
	 * [message] alone when it is not a compound status.
	 *
	 * [CollectingStatusAlert] renders a status that concerns several objects as
	 * `<base message> [<id>: <detail>; <id>: <detail>]`, and the detail can differ from one object
	 * to the next. One status about missing revocation data can say of one certificate that none
	 * was found and of another that its chain is untrusted. Matched as a whole, the message would
	 * put every object it names into the category of whichever detail a pattern found first, so
	 * each object gets a text of its own, `<base message> [<id>: <detail>]`, and lands in the
	 * category its own detail calls for.
	 */
	private fun objectTexts(message: String): List<String> {
		val compound = COMPOUND_STATUS.matchEntire(message) ?: return listOf(message)
		val (head, entries) = compound.destructured
		return OBJECT_SEPARATOR.split(entries).map { "$head$it]" }
	}

	/**
	 * Try to match [message] against the known DSS warning patterns.
	 *
	 * [sanitize] calls it once per object of a compound status (see [objectTexts]), so each object
	 * is classified by its own detail. Identifiers are collected independently of the matching
	 * pattern, because an object's identifier comes *before* the detail text a pattern is anchored
	 * on, and every identifier [message] names is returned with the one category it matched.
	 *
	 * @return A pair of the matched [WarningCategory] and every DSS object identifier named
	 *   in the message (full certificate or timestamp hashes like `C-AAAA…`), or null when no
	 *   pattern matches. A message naming no identifier yields a single placeholder entry, so
	 *   every matched category reports at least one affected object.
	 */
	internal fun classify(message: String): Pair<WarningCategory, Set<String>>? {
		for ((category, patterns) in PATTERNS) {
			if (patterns.none { it.containsMatchIn(message) }) continue
			val ids = OBJECT_ID.findAll(message).map { it.value }.toSet()
			return category to ids.ifEmpty { setOf(PLACEHOLDER_ID) }
		}
		return null
	}

	/**
	 * The time by which newer revocation data is due for the certificates named in [message], as
	 * DSS reports it when it rejects revocation data for being older than the time it has to cover.
	 *
	 * The value is the `nextUpdate` of the rejected responses, so it is the issuer's own promise
	 * that newer data will exist *at or before* that time — augmenting earlier may well work, but
	 * augmenting after it is guaranteed to. When a message names several certificates, the latest
	 * of their times is taken: an earlier one would leave the certificates whose issuer has not
	 * refreshed yet still uncovered.
	 *
	 * @return The due time, or null when DSS reported none (no response carried a `nextUpdate`).
	 */
	private fun extractNextUpdate(message: String): Instant? =
		NEXT_UPDATE.findAll(message)
			.mapNotNull { runCatching { Instant.parse(it.groupValues[1]) }.getOrNull() }
			.maxOrNull()
	
	companion object {
		private const val PLACEHOLDER_ID = "_"

		/** The categories that say that no revocation data was found for a certificate. */
		private val NOTHING_FOUND_CATEGORIES =
			setOf(WarningCategory.REVOCATION_NOT_FOUND, WarningCategory.REVOCATION_POE_MISSING)

		private const val CERT_ID = """C-[A-F0-9]+"""
		private const val TS_ID = """T-[A-F0-9]+"""
		
		/**
		 * Matches every DSS object identifier — certificate or timestamp — named in a message.
		 *
		 * [CollectingStatusAlert] renders a compound status as
		 * `<base message> [<id>: <detail>; <id>: <detail>]`, so one raw warning can name several
		 * objects, each ahead of the detail that describes it.
		 */
		private val OBJECT_ID = Regex("""\b[CT]-[A-F0-9]{4,}\b""")

		/**
		 * Matches a compound status as a whole, capturing its head, which is the base message with
		 * the bracket that opens the object list, and its entries, which are what lies between that
		 * bracket and the closing one at the very end.
		 *
		 * The first bracket opens the list, as no base message DSS sets contains one. A status whose
		 * base message is blank starts with the bracket, and that alternative is tried first,
		 * because the details themselves can contain brackets, such as the times of a stale
		 * revocation detail.
		 */
		private val COMPOUND_STATUS = Regex("""(\[|.*? \[)(.+)]""")

		/**
		 * Where one entry of a compound status ends and the next begins. Only a semicolon followed
		 * by an object identifier and its colon counts, so punctuation within a detail cannot split it.
		 */
		private val OBJECT_SEPARATOR = Regex("""; (?=[A-Z]-[A-F0-9]{4,}: )""")

		/**
		 * What DSS logs of things that are as they should be, or that a user could not change: that a form has a
		 * signature field nobody has signed yet, that the image of a visible signature does not state its
		 * resolution, and that the address of a certificate's issuer gave none. A chain that is incomplete because
		 * of that is reported by the certificate whose issuer was not found (see [ISSUER_NOT_FOUND]).
		 */
		private val NOTHING_TO_DO = listOf(
			Regex("""Signature field with name '.*' does not contain a signature""", RegexOption.DOT_MATCHES_ALL),
			Regex("""Cannot access the image metadata : .*""", RegexOption.DOT_MATCHES_ALL),
			Regex("""No AIA certificates have been retrieved for a certificate with Id '$CERT_ID'"""),
		)

		/** What DSS logs when it finds no certificate of the issuer of a certificate, whose identifier it captures. */
		private val ISSUER_NOT_FOUND = Regex("""Issuer not found for certificate ($CERT_ID)""")

		/** How the line begins that DSS logs each time it reads a signature that none of its certificates verifies. */
		private const val SIGNER_NOT_DETERMINED =
			"Determining signing certificate from certificate candidates list failed"

		/** What DSS logs when it cannot download a certificate's revocation data from an address. */
		private val FAILED_DOWNLOAD = listOf(
			Regex("""Unable to retrieve OCSP response.*?'$CERT_ID'"""),
			Regex("""Unable to retrieve CRL.*?'$CERT_ID'"""),
		)

		private const val ISO_INSTANT = """\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z"""

		/**
		 * Captures the time by which newer revocation data is due, as DSS renders it with
		 * `DSSUtils.formatDateToRFC` — RFC 3339, always in UTC.
		 *
		 * Both of DSS's wordings are accepted: the per-certificate detail of a status
		 * (`The nextUpdate available after : [<time>]`) and the aggregated status message
		 * (`NextUpdate time : <time>`).
		 */
		private val NEXT_UPDATE = Regex(
			"""nextUpdate (?:available after|time)\s*:\s*\[?($ISO_INSTANT)]?""",
			RegexOption.IGNORE_CASE,
		)
		
		/**
		 * Warning patterns per category, tried in iteration order; the first category with a
		 * matching pattern wins. A compound status is matched one object at a time, as its base
		 * message followed by that object's entry (see [objectTexts]).
		 *
		 * The order is load-bearing. DSS fills its three revocation statuses — missing revocation
		 * data, an uncovered proof-of-existence, and revocation data that predates the best
		 * signature time — from one per-certificate check, so they share its details: the chain
		 * is untrusted, no revocation data was found for the certificate, or none was found after
		 * the time it has to cover. The detail decides the category, and the status refines it:
		 * - An untrusted chain is [WarningCategory.REVOCATION_UNTRUSTED_CHAIN] whichever status
		 *   reports it, so that category is tried first.
		 * - No revocation data at all is [WarningCategory.REVOCATION_POE_MISSING] in a
		 *   proof-of-existence status and [WarningCategory.REVOCATION_NOT_FOUND] in the other two.
		 * - Only data older than the time it has to cover is stale: for a proof-of-existence that is
		 *   [WarningCategory.REVOCATION_POE_STALE], and for the signing chain
		 *   [WarningCategory.FRESH_REVOCATION_MISSING]. Both name that detail, so a detail DSS adds
		 *   in a later version is not reported as stale.
		 *
		 * Every category keyed on a base message has to be tried before
		 * [WarningCategory.REVOCATION_NOT_FOUND], whose `No revocation data found` matches all of
		 * those details, or a proof-of-existence warning would be reported as a failed CRL/OCSP
		 * download.
		 */
		private val PATTERNS: Map<WarningCategory, List<Regex>> = mapOf(
		
			WarningCategory.REVOCATION_UNTRUSTED_CHAIN to listOf(
				Regex("""Revocation data is skipped for untrusted certificate"""),
				Regex("""External revocation check is skipped for untrusted certificate\s*:\s*$CERT_ID"""),
			),
			
			WarningCategory.REVOCATION_POE_MISSING to listOf(
				Regex("""Revocation data is missing for one or more POE.*?No revocation data found for certificate"""),
			),
			
			WarningCategory.REVOCATION_POE_STALE to listOf(
				Regex("""Revocation data is missing for one or more POE.*?No revocation data found after the best signature time"""),
			),
			
			WarningCategory.FRESH_REVOCATION_MISSING to listOf(
				Regex("""Fresh revocation data is missing.*?No revocation data found after the best signature time"""),
			),
			
			WarningCategory.CERTIFICATE_REVOKED to listOf(
				Regex("""Revoked/Suspended certificate\(s\) detected"""),
			),
			
			WarningCategory.TIMESTAMP_BROKEN to listOf(
				Regex("""Broken timestamp\(s\) detected"""),
			),
			
			WarningCategory.REVOCATION_AFTER_CERTIFICATE_EXPIRY to listOf(
				Regex("""was not issued during the validity period of the certificate"""),
			),

			WarningCategory.REVOCATION_ACCESS_POINT_MISSING to listOf(
				Regex("""certificate\s+'$CERT_ID'\s+requires a revocation data.*?no revocation access location points"""),
			),

			WarningCategory.REVOCATION_NOT_FOUND to listOf(
				Regex("""No revocation found for the certificate $CERT_ID"""),
				Regex("""No revocation data found"""),
				Regex("""Revocation data is missing for one or more certificate"""),
			) + FAILED_DOWNLOAD,
			
			WarningCategory.REVOCATION_STATUS_UNKNOWN to listOf(
				Regex("""certificate\s+'$CERT_ID'\s+is not known to be not revoked"""),
				Regex("""certificate\s+'$CERT_ID'\s+does not contain a valid revocation data"""),
			),
			
			WarningCategory.TIMESTAMP_UNTRUSTED to listOf(
				Regex("""POE extraction is skipped for untrusted timestamp\s*:\s*$TS_ID"""),
			),
			
			WarningCategory.CERTIFICATE_PARSE_ERROR to listOf(
				Regex("""Unable to load the alternative name"""),
				Regex("""Unable to parse the certificatePolicies extension"""),
				Regex("""Unable to retrieve the ASN1Sequence"""),
			),
			
			WarningCategory.TSP_FAILURE to listOf(
				Regex("""TSP Failure info.*?PKIFailureInfo"""),
				Regex("""No timestamp token has been retrieved"""),
			),
		)
	}
	
	/**
	 * Known categories of DSS warnings with user-facing summary templates.
	 */
	enum class WarningCategory {
		
		/**
		 * Revocation data shows a certificate in the chain of a signature in the document revoked or
		 * suspended before the earliest time the signature is proven to have existed, or gives its
		 * status as unknown, so the signature cannot be trusted. Declared first, so that its summary
		 * comes before every other.
		 *
		 * DSS raises it through `alertOnRevokedCertificate` while it gathers the validation data at
		 * B-LT and B-LTA, for every signature in the document. While signing it mostly concerns another
		 * signature: [DssSigningRepository] refuses to sign with a certificate whose revocation data
		 * says *revoked* before the key signs, but lets through one whose status is unknown, which DSS
		 * reports here too.
		 *
		 * Reported in every operation, and deliberately neither revocation-related nor blocking: the
		 * revocation data was obtained, so the confirmation prompt, which says it could not be
		 * embedded, would misstate the case, and no later augmentation changes what the data says.
		 */
		CERTIFICATE_REVOKED {
			override fun toSummary(ids: Set<String>, nextUpdate: Instant?) =
				LocalizableText.of(MessageKey.WARNING_CERTIFICATE_REVOKED, pluralCerts(ids.size))
		},
		
		/**
		 * CRL/OCSP revocation data could not be obtained for one or more certificates: a download
		 * failed, or DSS found none at all for a certificate that needs it.
		 */
		REVOCATION_NOT_FOUND {
			override fun toSummary(ids: Set<String>, nextUpdate: Instant?) =
				LocalizableText.of(MessageKey.WARNING_REVOCATION_NOT_FOUND, pluralCerts(ids.size))
		},
		
		/**
		 * Revocation data was retrieved for a certificate but rejected because it was issued after
		 * that certificate had expired.
		 *
		 * DSS enforces this in `RevocationDataVerifier`: a response whose `thisUpdate` postdates the
		 * certificate's `notAfter` is discarded unless the issuer explicitly asserts knowledge of the
		 * period — a CRL `expiredCertsOnCRL` extension, an OCSP `archiveCutoff`, or a matching
		 * `certHash`. Absent those, the issuer is not vouching for the certificate's status after its
		 * expiry, so the data cannot support long-term validation.
		 *
		 * Unlike [REVOCATION_NOT_FOUND] this is terminal for the affected certificate: no later
		 * attempt can succeed, because the window in which usable revocation data existed has closed.
		 * The material had to be embedded while the certificate was still valid.
		 */
		REVOCATION_AFTER_CERTIFICATE_EXPIRY {
			override fun toSummary(ids: Set<String>, nextUpdate: Instant?) =
				LocalizableText.of(
					MessageKey.WARNING_REVOCATION_AFTER_CERTIFICATE_EXPIRY,
					pluralCerts(ids.size),
				)
		},

		/**
		 * A certificate whose revocation status has to be checked names nowhere to check it — it
		 * carries neither a CRL distribution point nor an OCSP address — so DSS disregards the
		 * timestamp or revocation response signed under it while gathering validation data.
		 *
		 * DSS enforces this in `RevocationDataVerifier` for every certificate in the chain of a
		 * timestamp or a revocation response that is neither a trust anchor nor self-signed, and it
		 * does so *before* looking for revocation data: a certificate that announces no access point
		 * is rejected for its configuration, even when its status could be established from data
		 * obtained some other way. In practice it is raised for the certificate of a timestamp
		 * authority that publishes no revocation information, whose timestamps then count as no proof
		 * of existence when DSS decides which revocation data is fresh enough.
		 *
		 * Deliberately neither revocation-related nor blocking. The refusal belongs to that
		 * bookkeeping; the validation process judges the same timestamp on its own terms, and a
		 * document whose TSA certificate names no access point still validates when the certificate's
		 * status is known from elsewhere. When it is not, the gap is reported by
		 * [REVOCATION_NOT_FOUND] or [REVOCATION_STATUS_UNKNOWN], which carry the consequence — this
		 * category names the cause, as [TIMESTAMP_UNTRUSTED] does for an untrusted authority. Retrying
		 * cannot change it: only an authority whose certificate names an access point avoids it.
		 */
		REVOCATION_ACCESS_POINT_MISSING {
			override fun toSummary(ids: Set<String>, nextUpdate: Instant?) =
				LocalizableText.of(MessageKey.WARNING_REVOCATION_ACCESS_POINT_MISSING, pluralCerts(ids.size))
		},

		/**
		 * Revocation checks were skipped because the certificate chain ends at no trusted
		 * certificate, whether the user trusts one or a trusted list does.
		 */
		REVOCATION_UNTRUSTED_CHAIN {
			override fun toSummary(ids: Set<String>, nextUpdate: Instant?) =
				LocalizableText.of(MessageKey.WARNING_REVOCATION_UNTRUSTED_CHAIN, pluralCerts(ids.size))
		},
		
		/**
		 * A certificate's revocation status could not be confirmed (neither revoked nor good).
		 */
		REVOCATION_STATUS_UNKNOWN {
			override fun toSummary(ids: Set<String>, nextUpdate: Instant?) =
				LocalizableText.of(MessageKey.WARNING_REVOCATION_STATUS_UNKNOWN, pluralCerts(ids.size))
		},
		
		/**
		 * No revocation data at all could be collected for a certificate whose
		 * proof-of-existence a timestamp has to cover.
		 */
		REVOCATION_POE_MISSING {
			override fun toSummary(ids: Set<String>, nextUpdate: Instant?) =
				LocalizableText.of(MessageKey.WARNING_REVOCATION_POE_MISSING, pluralCerts(ids.size))
		},
		
		/**
		 * Revocation data was collected, but every response predates the timestamp whose
		 * proof-of-existence it has to cover, so DSS does not count it.
		 *
		 * The gap is genuine — a response issued before the timestamp cannot say whether the
		 * certificate was revoked at the moment the timestamp vouches for — so the warning is
		 * always reported. It is deliberately **not** revocation-related, and therefore does not
		 * raise the confirmation prompt: the data was obtained and embedded, and signing again
		 * reproduces the condition exactly, so there is nothing for the signer to decide. Only
		 * augmenting the signature once newer revocation data is published closes the gap.
		 *
		 * Expected when signing straight to B-LT, because the timestamp is created moments before
		 * the revocation data is fetched: only a responder that signs a fresh response per request
		 * can produce a `thisUpdate` later than the timestamp, and a cached response never can.
		 */
		REVOCATION_POE_STALE {
			override fun toSummary(ids: Set<String>, nextUpdate: Instant?) =
				if (nextUpdate == null) {
					LocalizableText.of(MessageKey.WARNING_REVOCATION_POE_STALE_GENERIC, pluralCerts(ids.size))
				} else {
					LocalizableText.of(
						MessageKey.WARNING_REVOCATION_POE_STALE_BY_TIME,
						pluralCerts(ids.size),
						nextUpdate.toString(),
					)
				}
		},

		/**
		 * Revocation data was collected for the signing chain, but every response predates the
		 * signature's own timestamp, so none of it covers the moment the signature was made.
		 *
		 * The signing-chain counterpart of [REVOCATION_POE_STALE], raised by DSS's
		 * `alertOnNoRevocationAfterBestSignatureTime`. Unavoidable while signing — no revocation
		 * data in existence can postdate a signature that is only being made now — which is why it
		 * is suppressed there. When validating it is worth reporting, because it then says that
		 * nothing covering the signature could be obtained *since*, either.
		 */
		FRESH_REVOCATION_MISSING {
			override fun toSummary(ids: Set<String>, nextUpdate: Instant?) =
				if (nextUpdate == null) {
					LocalizableText.of(MessageKey.WARNING_FRESH_REVOCATION_MISSING_GENERIC, pluralCerts(ids.size))
				} else {
					LocalizableText.of(
						MessageKey.WARNING_FRESH_REVOCATION_MISSING_BY_TIME,
						pluralCerts(ids.size),
						nextUpdate.toString(),
					)
				}
		},
		
		/**
		 * A timestamp in the document fails verification: its signature does not verify, the certificate
		 * of its server is missing, or the data it covers was changed or cannot be found, so it proves
		 * nothing.
		 *
		 * DSS raises it through `alertOnInvalidTimestamp` while it gathers the validation data, for
		 * every timestamp it processes, with the detail `Signature is not intact!` whichever of those
		 * checks failed. An extension finds the document timestamps among them itself, as it hides them
		 * from DSS ([TimestampHidingPdfObjectFactory]). Reported in every operation, but neither
		 * revocation-related nor blocking: it mostly concerns a timestamp already in the document, which
		 * neither signing nor augmenting can mend. Declared after the revocation categories and before
		 * the other timestamp ones, so that its summary leads the timestamp summaries.
		 */
		TIMESTAMP_BROKEN {
			override fun toSummary(ids: Set<String>, nextUpdate: Instant?) =
				LocalizableText.of(MessageKey.WARNING_TIMESTAMP_BROKEN, pluralTimestamps(ids.size))
		},
		
		/**
		 * A timestamp's proof-of-existence could not be established because the TSA
		 * is not in the trusted list.
		 */
		TIMESTAMP_UNTRUSTED {
			override fun toSummary(ids: Set<String>, nextUpdate: Instant?) =
				LocalizableText.of(MessageKey.WARNING_TIMESTAMP_UNTRUSTED, pluralTimestamps(ids.size))
		},
		
		/**
		 * One or more certificates contain malformed ASN.1 extensions that could not be
		 * parsed. Typically caused by non-standard third-party certificates (e.g., FreeTSA).
		 */
		CERTIFICATE_PARSE_ERROR {
			override fun toSummary(ids: Set<String>, nextUpdate: Instant?) =
				LocalizableText.of(MessageKey.WARNING_CERTIFICATE_PARSE_ERROR)
		},
		
		/**
		 * The timestamp server returned a failure or its response could not be processed.
		 * This is a non-fatal warning captured from the DSS log; if the TSP failure was
		 * critical, the operation would have failed with a dedicated timestamp error instead.
		 */
		TSP_FAILURE {
			override fun toSummary(ids: Set<String>, nextUpdate: Instant?) =
				LocalizableText.of(MessageKey.WARNING_TSP_FAILURE)
		};
		
		/**
		 * Produce the locale-independent summary for all [ids] that fell into this category: a
		 * [LocalizableText.Keyed] carrying this category's [MessageKey] and the arguments it needs.
		 * The certificate or timestamp count is baked into the arguments as its English phrase, which
		 * [LocalizableText.english] renders directly and a localizing frontend re-derives per locale.
		 *
		 * @param nextUpdate The time by which the issuers promise newer revocation data, when DSS
		 *   reported one. Only categories raised by revocation data being older than the time it has
		 *   to cover act on it — selecting a template variant that names the time; every other
		 *   category ignores it.
		 */
		abstract fun toSummary(ids: Set<String>, nextUpdate: Instant? = null): LocalizableText
		
		/**
		 * Whether this category indicates that revocation data could not be obtained.
		 *
		 * Used to trigger the revocation warning confirmation flow when signing
		 * at B-LT or B-LTA level.
		 */
		val isRevocationRelated: Boolean
			get() = this in REVOCATION_CATEGORIES

		/**
		 * Whether this category means an augmentation could not embed the long-term validation
		 * material the requested level needs.
		 *
		 * Deliberately a wider set than [isRevocationRelated], because the same DSS condition means
		 * different things in the two operations. While *signing*, revocation data that cannot be
		 * retrieved is noise as long as the signature reaches its level: the alert fires in the verifier's
		 * pre-extension check, before the PAdES extension embeds anything, and the signing path
		 * suppresses it for that reason, and judges the finished signature by its level. While
		 * *augmenting an already-signed document*, embedding that data is the entire operation, so the
		 * same condition means the document did not reach the requested level and the output must not
		 * be presented as if it had.
		 */
		val blocksLongTermMaterial: Boolean
			get() = this in LONG_TERM_MATERIAL_CATEGORIES

		/**
		 * The English phrase for [count] certificates, baked into a summary's arguments so that
		 * [LocalizableText.english] renders correctly; a localizing frontend re-derives the phrase
		 * from the affected-entity count in its own locale.
		 */
		protected fun pluralCerts(count: Int) =
			if (count == 1) "1 certificate" else "$count certificates"

		/**
		 * The English phrase for [count] timestamps, baked into a summary's arguments so that
		 * [LocalizableText.english] renders correctly; a localizing frontend re-derives the phrase
		 * from the affected-entity count in its own locale.
		 */
		protected fun pluralTimestamps(count: Int) =
			if (count == 1) "1 timestamp" else "$count timestamps"

		companion object {
			private val REVOCATION_CATEGORIES = setOf(
				REVOCATION_STATUS_UNKNOWN,
				REVOCATION_POE_MISSING,
			)

			/**
			 * Categories that mean the requested long-term material is absent from the output.
			 *
			 * [REVOCATION_POE_STALE] and [FRESH_REVOCATION_MISSING] are excluded on purpose: the data
			 * *was* obtained and embedded, it merely does not yet cover the time it has to. Augmenting
			 * again once the issuer publishes newer data closes that gap, so the output is a genuine
			 * step forward rather than a failed one.
			 */
			private val LONG_TERM_MATERIAL_CATEGORIES = setOf(
				REVOCATION_NOT_FOUND,
				REVOCATION_AFTER_CERTIFICATE_EXPIRY,
				REVOCATION_STATUS_UNKNOWN,
				REVOCATION_POE_MISSING,
			)
		}
	}
}

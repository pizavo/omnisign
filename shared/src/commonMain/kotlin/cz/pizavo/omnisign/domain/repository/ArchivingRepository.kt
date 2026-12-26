package cz.pizavo.omnisign.domain.repository

import cz.pizavo.omnisign.domain.model.config.ResolvedConfig
import cz.pizavo.omnisign.domain.model.parameters.ArchivingParameters
import cz.pizavo.omnisign.domain.model.result.ArchivingResult
import cz.pizavo.omnisign.domain.model.result.DocumentTimestampInfo
import cz.pizavo.omnisign.domain.model.result.OperationResult
import cz.pizavo.omnisign.domain.model.result.RenewalAssessment
import cz.pizavo.omnisign.domain.model.result.RenewalNeed
import cz.pizavo.omnisign.domain.model.result.RenewalReason
import cz.pizavo.omnisign.domain.repository.ArchivingRepository.Companion.DEFAULT_RENEWAL_BUFFER_DAYS

/**
 * Repository for post-signing document extension and archival renewal.
 */
interface ArchivingRepository {
	
	/**
	 * Extend an already-signed PDF to a higher PAdES level.
	 *
	 * Covers all promotion paths:
	 * - B-B → B-T (add RFC 3161 timestamp)
	 * - B-T → B-LT (embed CRL/OCSP revocation data)
	 * - B-LT → B-LTA (add archival document timestamp)
	 * - B-LTA → B-LTA (archival renewal — re-timestamp before expiry)
	 *
	 * An extension covers every signature of the document, which may have different levels: afterwards each
	 * has at least the target level, and one that was above it keeps its own. When every signature is above
	 * it already, the extension is refused with a
	 * [cz.pizavo.omnisign.domain.model.error.ArchivingError.TargetLevelNotHigher], as one to B-B always is.
	 * One to B-T whose timestamp would take the long-term validation data of a signature away is refused with a
	 * [cz.pizavo.omnisign.domain.model.error.ArchivingError.LongTermDataLost].
	 *
	 * A signature that does not verify gains nothing by an extension, but it does not keep the others from theirs:
	 * a warning tells of it, and the result speaks of the others alone. A document none of whose signatures verifies is
	 * refused with a [cz.pizavo.omnisign.domain.model.error.ArchivingError.SignaturesBroken].
	 *
	 * A TSA endpoint must be configured in [ArchivingParameters.resolvedConfig] for any
	 * target level of B-T or above. The timestamps requested from it digest with the hash algorithm
	 * it is set to, which the extension refuses with a
	 * [cz.pizavo.omnisign.domain.model.error.ConfigurationError.InvalidConfiguration] when
	 * [cz.pizavo.omnisign.domain.service.TimestampHashAlgorithmGuard] does: it is disabled, or past
	 * its expiration date under a FAIL level.
	 *
	 * A trust store that cannot be read, or that cannot read one of the certificates it trusts for the
	 * profile, fails the extension with its [cz.pizavo.omnisign.domain.model.error.TrustStoreError],
	 * before anything is requested from the TSA.
	 *
	 * @param parameters Extension parameters including the target level.
	 * @return Result with the output path and applied level, or an [cz.pizavo.omnisign.domain.model.error.ArchivingError].
	 */
	suspend fun extendDocument(parameters: ArchivingParameters): OperationResult<ArchivingResult>
	
	/**
	 * Assess what [filePath] needs to keep — or to reach — long-term protection.
	 *
	 * The decision is driven by the level the document is actually at, because each level is missing
	 * something different and each gap has its own deadline:
	 *
	 * - **Below B-LT** — no usable revocation data. It must be embedded before the *signing*
	 *   certificate expires, after which most authorities issue no acceptable revocation data for it
	 *   any more. Reported as [RenewalReason.BELOW_LT] straight away rather than at some timestamp's
	 *   expiry, or as [RenewalNeed.UNRECOVERABLE] when that deadline has passed and none can be had.
	 * - **B-LT** — revocation data is present but nothing proves when it existed. It is sealed with
	 *   an archival timestamp ([RenewalReason.LT_NOT_SEALED]) before the earlier of its `nextUpdate`
	 *   and its issuer's expiry, or refreshed first ([RenewalReason.LT_REFRESH_NEEDED]) when it
	 *   predates the earliest timestamp that proves the signature existed, a signature timestamp or
	 *   the document timestamp of an extension from B-B, and so covers nothing.
	 * - **B-LTA** — protection is complete and merely ages. Here, and only here, the
	 *   **coverage-aware** rule applies: renewal is due when a timestamp that no current document
	 *   timestamp seals approaches its signing (TSA) certificate's expiry
	 *   ([RenewalReason.TIMESTAMP_EXPIRING]) or its algorithms age out
	 *   ([RenewalReason.ALGORITHM_WEAKENING]), or are refused already
	 *   ([RenewalAssessment.algorithmRefused]). Timestamps already covered by a current document
	 *   timestamp are ignored, so a document is not re-timestamped on every run once an inner
	 *   timestamp ages.
	 *
	 * A document is at the level of its lowest signature, and below B-LTA only the signatures that lack
	 * what the step brings decide on it and on its deadline: the signing certificate of one that is
	 * archived already may have expired long ago. An archive timestamp that is due comes before a
	 * signature below B-LT, though, as the protection it gives the others would run out, and before one whose
	 * revocation data should be refreshed when there is no newer data to be had.
	 *
	 * A signature below B-LTA is lost ([RenewalAssessment.lostSignatures]) when its signing certificate has
	 * expired, the document holds no revocation data that counts for that certificate, and its authority has
	 * none either. It is asked for some, online, each time a signature would be given up, until it has answered.
	 * One that does not verify is lost at every level, whatever its certificate says.
	 * The document is then assessed as if it were not there, and only one whose signatures are all lost is
	 * [RenewalNeed.UNRECOVERABLE], or due for one more attempt when some are at B-LT. The exception is a
	 * document DSS extends no more, for any of its signatures: one with a signature whose certificate expired
	 * before any timestamp covered it, while a signature still lacks a timestamp, unless the configuration
	 * allows expired certificates.
	 *
	 * When a renewal-relevant timestamp's signing certificate cannot be resolved — so its expiry is
	 * unknown — the status cannot be determined and a
	 * [cz.pizavo.omnisign.domain.model.error.ArchivingError.RenewalStatusUndeterminable] is returned
	 * rather than silently treating the document as not needing renewal.
	 *
	 * The level depends on which certificates count as trust anchors, so it is judged under
	 * [resolvedConfig]: the configuration of the extension the assessment decides on, such as a
	 * renewal job's profile. Judged under other anchors, a conformant B-LT document can read as B-T
	 * and be assessed against the wrong deadline. A trust store that cannot be read, or that cannot read
	 * one of these certificates, therefore fails the assessment with its
	 * [cz.pizavo.omnisign.domain.model.error.TrustStoreError], even for a document an earlier assessment
	 * found not to need renewal. The algorithms age out by that configuration's dates too, its
	 * expiration date overrides included, so that renewal and validation agree on them. A custom policy
	 * file it names that cannot be read is reported with the assessment
	 * ([RenewalAssessment.unreadPolicyFile]).
	 *
	 * @param filePath Absolute path to the PAdES document to inspect.
	 * @param renewalBufferDays Number of days before a timestamp certificate's expiry at which
	 *   renewal is considered necessary. Defaults to [DEFAULT_RENEWAL_BUFFER_DAYS]. It applies to the
	 *   B-LTA aging case only: the lower levels are missing material that is available now and will
	 *   not be later, so there is nothing to wait for.
	 * @param resolvedConfig The configuration whose trust anchors judge the document's level and whose
	 *   dates its algorithms are held to, or `null` to use the active profile's.
	 * @return The [RenewalAssessment] — what the document needs, why, and by when — or an
	 *   [cz.pizavo.omnisign.domain.model.error.ArchivingError].
	 */
	suspend fun needsArchivalRenewal(
		filePath: String,
		renewalBufferDays: Int = DEFAULT_RENEWAL_BUFFER_DAYS,
		resolvedConfig: ResolvedConfig? = null,
	): OperationResult<RenewalAssessment>
	
	/**
	 * Perform a lightweight check of the document to determine its current timestamp
	 * and signature level state.
	 *
	 * It fetches no CRL or OCSP data, but it is not offline: it uses the trusted lists
	 * [resolvedConfig] selects, which a cold cache has to download first, and a certificate whose
	 * issuer the document does not carry may have that issuer downloaded through its Authority
	 * Information Access URL. Callers on an interactive path should run it in the background.
	 *
	 * The level is judged under [resolvedConfig]'s trust anchors, which should be those of the
	 * extension the check informs, so that the options it offers fit the level the extension will
	 * find. A trust store that cannot be read, or that cannot read one of these certificates, fails the
	 * check with its [cz.pizavo.omnisign.domain.model.error.TrustStoreError].
	 *
	 * @param inputBytes Raw bytes of the PDF document to inspect.
	 * @param resolvedConfig The configuration whose trust anchors judge the document's level, or
	 *   `null` to use the active profile's.
	 * @return A [DocumentTimestampInfo] summarising the document state, or an error.
	 */
	suspend fun getDocumentTimestampInfo(
		inputBytes: ByteArray,
		resolvedConfig: ResolvedConfig? = null,
	): OperationResult<DocumentTimestampInfo>
	
	companion object {
		/** Default number of days before expiry at which archival renewal is triggered. */
		const val DEFAULT_RENEWAL_BUFFER_DAYS: Int = 90
	}
}

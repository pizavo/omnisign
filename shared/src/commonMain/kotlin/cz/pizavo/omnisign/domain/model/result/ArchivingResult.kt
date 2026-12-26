package cz.pizavo.omnisign.domain.model.result

import cz.pizavo.omnisign.domain.model.config.enums.SignatureLevel

/**
 * Result of an archiving operation.
 *
 * Carries the extended document as raw bytes; the caller at the platform boundary decides
 * where (or whether) to persist them — the CLI and desktop write to a chosen path, the server
 * streams them back in the HTTP response, and the web target hands them to the browser download.
 *
 * An extension covers every signature of the document, so what the document reached is the lowest level
 * of them, and [fallsShortOf] tells whether that is the one asked for.
 *
 * @property outputBytes Raw bytes of the extended PDF.
 * @property outputName Suggested document name for the extended output.
 * @property newSignatureLevel Enum name of the PAdES level the output document actually reached, such
 *   as `PADES_BASELINE_LTA`, as read back from [outputBytes]. For a document whose signatures all fall
 *   outside the four PAdES baseline levels it is the level whose additions they hold. Because it has to
 *   name something, it falls back to the requested level when the produced document could not be
 *   inspected at all; [achievedLevel] is the field that distinguishes both cases, and a caller deciding
 *   anything of consequence should read that one instead.
 * @property achievedLevel The level reached, typed — or `null` when it could not be determined,
 *   because reading its signatures back failed or they all fall outside the four PAdES baseline
 *   levels. The output opens all the same, as one that does not is never returned.
 *   `null` means *unknown*, not *low*: it is deliberately distinct from a level below the
 *   requested one, so a caller can refuse to act on an unconfirmed result rather than assume either
 *   way.
 * @property annotatedWarnings Warnings enriched with affected entity IDs for tooltip display. When the
 *   document is below the level asked for, or what it reached cannot be read back, the first says so, and
 *   why ([levelShortfall]).
 * @property rawWarnings Original, unsanitized warning strings from DSS for verbose / JSON output.
 * @property revocationDataMissing Whether the extension could not embed the revocation data the
 *   requested level needs. The level can read as reached all the same, as when the only data for a
 *   certificate was issued after that certificate expired, or when it is older than the signature or
 *   timestamp it has to cover and a download that was to refresh it failed. The bytes are still returned —
 *   they carry whatever the extension did achieve — but a caller must not present them as the requested
 *   level: the desktop asks before saving them and the renewal scheduler refuses to overwrite the original
 *   with them.
 * @property revocationNotRefreshed Whether the extension embedded revocation data that still does not
 *   postdate the signature it has to cover — meaning the issuer had published nothing newer, so the
 *   operation obtained nothing the document did not already have. With [revocationDataMissing] set too, it
 *   does not mean that, as the newer data may only have failed to download. Distinct from
 *   [revocationDataMissing]: the output is sound and keeps its level, and only the *point* of this
 *   particular run came to nothing. A caller offering to save it should say so first, because
 *   repeating the operation now will achieve just as little; [annotatedWarnings] carries the time
 *   after which it will not. Only ever set for a target of B-LT or higher, the levels for which
 *   revocation data is the thing being asked for.
 * @property missingDataUnobtainable Whether [revocationDataMissing] is set only for certificates that no
 *   later renewal gets data for either: signing certificates that have expired, what a signature lost for
 *   that reason ([LostSignature]) uses alone, and those that only signatures archived before this extension
 *   use, which renewal looks for no data for. The other signatures lack nothing, so renewal keeps the
 *   document for their sake.
 * @property hidesMissingData Whether the extension brought a signature up to B-LT or higher that still lacks data
 *   a later renewal could obtain. None would look for it, as the signature reads as complete, so renewal does not
 *   keep such a document. Only ever set with [revocationDataMissing] and without [missingDataUnobtainable]. When
 *   those say that data can still be had and this is not set, it is missing only for signatures the extension did
 *   not bring up: ones still below B-LT, which the next renewal looks at again, or ones that had data before. Nor
 *   is this set when the certificate behind a timestamp that no other covered before ends within a week, since what
 *   the timestamp protects would be lost while the renewal waits.
 */
data class ArchivingResult(
    val outputBytes: ByteArray,
    val outputName: String,
    val newSignatureLevel: String,
    override val annotatedWarnings: List<AnnotatedWarning> = emptyList(),
    val rawWarnings: List<String> = emptyList(),
    val revocationDataMissing: Boolean = false,
    override val achievedLevel: SignatureLevel? = null,
    val revocationNotRefreshed: Boolean = false,
    val missingDataUnobtainable: Boolean = false,
    val hidesMissingData: Boolean = false,
) : LevelOutcome {
    /**
     * Plain-text English warning summaries derived from [annotatedWarnings] for backward-compatible
     * consumers (CLI, JSON). Frontends that localize render [annotatedWarnings] directly instead.
     */
    val warnings: List<String>
        get() = annotatedWarnings.map { it.summary.english() }

    /**
     * Whether the document is below the [requested] level, or may be.
     *
     * [achievedLevel] is also `null` for a document whose signatures DSS reads at none of the baseline
     * levels, as it does plain PKCS#7 ones. Such a document can hold all that the requested level adds to
     * a signature, so without a level it falls short only when the extension says so ([levelShortfall]).
     */
    override fun fallsShortOf(requested: SignatureLevel): Boolean =
        achievedLevel?.let { it < requested } ?: (levelShortfall != null)

    /**
     * Structural equality that compares [outputBytes] by content rather than by reference.
     */
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ArchivingResult) return false
        return outputBytes.contentEquals(other.outputBytes) &&
                outputName == other.outputName &&
                newSignatureLevel == other.newSignatureLevel &&
                annotatedWarnings == other.annotatedWarnings &&
                rawWarnings == other.rawWarnings &&
                revocationDataMissing == other.revocationDataMissing &&
                achievedLevel == other.achievedLevel &&
                revocationNotRefreshed == other.revocationNotRefreshed &&
                missingDataUnobtainable == other.missingDataUnobtainable &&
                hidesMissingData == other.hidesMissingData
    }

    /**
     * Hash code consistent with [equals], hashing [outputBytes] by content.
     */
    override fun hashCode(): Int {
        var result = outputBytes.contentHashCode()
        result = 31 * result + outputName.hashCode()
        result = 31 * result + newSignatureLevel.hashCode()
        result = 31 * result + annotatedWarnings.hashCode()
        result = 31 * result + rawWarnings.hashCode()
        result = 31 * result + revocationDataMissing.hashCode()
        result = 31 * result + achievedLevel.hashCode()
        result = 31 * result + revocationNotRefreshed.hashCode()
        result = 31 * result + missingDataUnobtainable.hashCode()
        result = 31 * result + hidesMissingData.hashCode()
        return result
    }
}

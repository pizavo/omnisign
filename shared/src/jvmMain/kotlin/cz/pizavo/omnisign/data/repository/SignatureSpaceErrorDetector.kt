package cz.pizavo.omnisign.data.repository

/**
 * Recognises the one failure that means the finished CMS signature did not fit the `/Contents`
 * placeholder reserved for it before the document was digested.
 *
 * A PDF signature covers the file through `/ByteRange`, whose offsets must be fixed before the CMS
 * exists, so the space is reserved up front and cannot grow afterwards without invalidating the
 * digest just signed (see [DssSigningRepository]'s `contentSizeForLevel`). When the real signature
 * exceeds that reservation, the save is aborted and nothing is written — the input document is left
 * untouched, but the private-key operation and any timestamp request have already been spent.
 *
 * DSS checks the size itself before it hands the signature to PDFBox, for a signature and for a
 * document timestamp alike, and refuses one that does not fit with an `IllegalArgumentException`;
 * PDFBox's own check, which raises an `IOException` from its writer, fires on the same condition
 * and so is reached only if DSS ever stops checking first. Unlike [DocumentInputErrorDetector],
 * which keys off dedicated DSS exception types, neither failure has a type of its own, so the
 * message text is the only signal available. Matching is therefore restricted to the invariant
 * fragment of each text and is case-insensitive; if an upgrade reworded both, the failure would
 * fall back to the operation's generic error, which is the behaviour that existed before this
 * detector.
 */
class SignatureSpaceErrorDetector {

	/**
	 * Whether [exception] — or anything in its cause chain — reports that the signature did not fit
	 * its reserved space.
	 */
	fun isSignatureTooLarge(exception: Throwable): Boolean =
		generateSequence(exception) { it.cause }
			.mapNotNull { it.message }
			.any { message -> OVERFLOW_FRAGMENTS.any { message.contains(it, ignoreCase = true) } }

	private companion object {
		/**
		 * Invariant fragments of the two messages that report an overflow: DSS's ("Unable to save a
		 * document. Reason : The signature size [30720] is too small for the signature value with a
		 * length [31000]. Use setContentSize(...) method to define a bigger length.") and PDFBox's
		 * writer's ("Can't write signature, not enough space; adjust it with
		 * SignatureOptions.setPreferredSignatureSize").
		 */
		val OVERFLOW_FRAGMENTS = listOf("is too small for the signature value", "not enough space")
	}
}

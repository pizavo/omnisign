package cz.pizavo.omnisign.data.repository

/**
 * What counts of the OCSP answers and the timestamps in a document (see [withAnswersOfRevokedResponders]).
 *
 * @property refused The identifiers of the answers that do not count, by that of the certificate they report on.
 * @property timestamps The identifiers of the timestamps that prove their time without a refused answer.
 */
internal data class CountingEvidence(val refused: Map<String, Set<String>>, val timestamps: Set<String>)

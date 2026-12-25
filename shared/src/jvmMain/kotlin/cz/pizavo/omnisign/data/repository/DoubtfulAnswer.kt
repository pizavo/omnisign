package cz.pizavo.omnisign.data.repository

import java.util.Date

/**
 * An OCSP answer whose signer's certificate was revoked, or that of the key by which the signer may answer, so that
 * it counts only when a timestamp proves that it is older than that.
 *
 * @property certificateId The identifier of the certificate it reports on.
 * @property answerId The identifier of the answer.
 * @property signerRevoked Since when its signer has no say because of that.
 */
internal class DoubtfulAnswer(val certificateId: String, val answerId: String, val signerRevoked: Date)

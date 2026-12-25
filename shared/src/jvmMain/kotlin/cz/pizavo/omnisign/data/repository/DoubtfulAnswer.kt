package cz.pizavo.omnisign.data.repository

import java.util.Date

/**
 * An OCSP answer whose signer's certificate was revoked, so that it counts only when a timestamp proves that it
 * is older than that.
 *
 * @property certificateId The identifier of the certificate it reports on.
 * @property answerId The identifier of the answer.
 * @property signerRevoked Since when the certificate of its signer is revoked.
 */
internal class DoubtfulAnswer(val certificateId: String, val answerId: String, val signerRevoked: Date)

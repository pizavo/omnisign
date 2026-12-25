package cz.pizavo.omnisign.data.repository

import java.util.Date

/**
 * An OCSP answer whose signer has no say any more, because its certificate was revoked, or because those of the key by
 * which it may answer were revoked or have expired, so that it counts only when a timestamp proves that it is older.
 *
 * @property certificateId The identifier of the certificate it reports on.
 * @property answerId The identifier of the answer.
 * @property signerSilent Since when its signer has no say.
 */
internal class DoubtfulAnswer(val certificateId: String, val answerId: String, val signerSilent: Date)

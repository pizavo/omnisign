package cz.pizavo.omnisign.domain.model.config

import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * When the status of a trust service began, as the lists compiled from its draft state it (ETSI TS 119612
 * clause 5.5.5), and which service and status that was. The draft may describe another service by now, under
 * the same name and even from the same certificate file, and the status of that one begins anew.
 *
 * @property typeIdentifier The type the service had ([TrustServiceDraft.typeIdentifier]).
 * @property identity What its certificate identified it by: a digest of the subject name and the public key,
 *   which a renewed certificate of the same service shares (clause 5.5.3).
 * @property status The status URI that began then.
 * @property since When a compiled list first gave the service that status, as an ISO 8601 date and time
 *   in UTC, a text that every format a configuration is saved or exported in holds as it is.
 */
@Serializable
data class TrustServiceStatusStart(
	val typeIdentifier: String,
	val identity: String,
	val status: String,
	val since: String,
)

/**
 * This draft with a start for the current status of every service: the one the service has, or else
 * [now] in whole seconds, the precision a trusted list states it in. Compiling the result, and keeping it
 * as the draft, makes every later list state the same start until the service or its status changes.
 *
 * @param identityOf What the certificate in the file at a path identifies its service by
 *   ([TrustServiceStatusStart.identity]).
 */
fun CustomTrustedListDraft.withStatusStarts(now: Instant, identityOf: (String) -> String): CustomTrustedListDraft {
	val moment = Instant.fromEpochSeconds(now.epochSeconds)
	return copy(
		trustServiceProviders = trustServiceProviders.map { provider ->
			provider.copy(
				services = provider.services.map { it.withStatusStart(moment, identityOf(it.certificatePath)) },
			)
		},
	)
}

/**
 * This service with the start it has, if that is one of the service with this type and [identity] in this
 * status, or else with [moment]. A start without a readable date counts as none, and so does one later than
 * [moment], as only a clock that ran ahead can have set it.
 */
private fun TrustServiceDraft.withStatusStart(moment: Instant, identity: String): TrustServiceDraft {
	val starting = TrustServiceStatusStart(typeIdentifier, identity, status, since = moment.toString())
	val kept = statusStart?.takeIf { start ->
		val since = Instant.parseOrNull(start.since)
		start.copy(since = starting.since) == starting && since != null && since <= moment
	}
	return copy(statusStart = kept ?: starting)
}

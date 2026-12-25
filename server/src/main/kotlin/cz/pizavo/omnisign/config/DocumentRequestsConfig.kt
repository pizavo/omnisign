package cz.pizavo.omnisign.config

/**
 * How many requests that carry a document the server takes at a time: the requests to validate, sign, timestamp or
 * inspect one, counted from before their upload is read until their answer has gone out, so while they are uploaded,
 * wait for their turn, run and are answered.
 *
 * The upload of each of them lies in the system's temporary directory in the meantime, so the directory's disk needs
 * room for [total] times [ServerConfig.maxFileSize], 9.8 GiB by default. A request over a limit is refused before its
 * upload is read (see [DocumentRequestPlaces][cz.pizavo.omnisign.api.DocumentRequestPlaces]).
 *
 * The defaults are far above what honest clients keep busy, since the server works on one document per processor at a
 * time, so they only stop a client that sends documents without end.
 *
 * @property total The most document requests of all clients together, 1 or more.
 * @property perClient The most document requests of one client, from 1 to [total]: by default half of [total], so that
 *   no client can take every place. A client is a signed-in user, or else an address (see
 *   [clientKey][cz.pizavo.omnisign.api.clientKey]).
 */
data class DocumentRequestsConfig(
	val total: Int = 100,
	val perClient: Int = total - total / 2,
)

package cz.pizavo.omnisign.ui.platform

/**
 * Wasm/JS — hands the configuration-export [bytes] to the browser download flow via [downloadBytes],
 * named `<suggestedName>.zip`. The archive is built server-side and fetched over the API (see
 * [cz.pizavo.omnisign.data.remote.RemoteConfigArchive]); the browser has no filesystem to write to
 * via a path, so a download is the web equivalent of the desktop save dialog.
 *
 * @return [SaveOutcome.SavedNameUnknown] once the download is triggered, [SaveOutcome.Failed] if the
 *   browser rejects it.
 */
actual suspend fun exportConfigArchive(bytes: ByteArray, suggestedName: String): SaveOutcome =
	downloadBytes(bytes, "$suggestedName.zip")

/**
 * Wasm/JS stub — configuration import has no browser backend: the server's configuration is
 * read-only over the API, so there is nothing to import into on the web target, and nothing is read
 * ([ReadOutcome.Cancelled]).
 */
actual suspend fun importConfigArchive(): ReadOutcome = ReadOutcome.Cancelled

package cz.pizavo.omnisign.domain.port

import cz.pizavo.omnisign.domain.model.result.OperationResult

/**
 * Port for exporting and importing the full application configuration as a portable archive — the
 * configuration plus the trusted certificates it depends on.
 *
 * Implemented on the JVM by `ConfigArchiveUseCase`, and on the web by `RemoteConfigArchive`, which
 * downloads the archive of the server's configuration and refuses an import, as that configuration is
 * read-only over the API. The web app therefore offers the export only.
 */
interface ConfigArchivePort {
	/**
	 * Build the full-configuration archive (global settings, every profile, and all trusted
	 * certificates) as ZIP bytes.
	 */
	suspend fun exportFullConfig(): OperationResult<ByteArray>

	/**
	 * Replace the entire current configuration with the contents of the [archive] ZIP bytes. On the web
	 * this always fails, with
	 * [cz.pizavo.omnisign.domain.model.error.ConfigurationError.saveNotSupportedOnWeb].
	 */
	suspend fun importFullConfig(archive: ByteArray): OperationResult<Unit>
}

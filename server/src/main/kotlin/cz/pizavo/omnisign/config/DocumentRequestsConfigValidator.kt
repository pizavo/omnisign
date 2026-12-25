package cz.pizavo.omnisign.config

/**
 * Validate the `documentRequests` block of `server.yml` at server startup.
 *
 * A limit of 0 or less, written to mean "no limit", would refuse every document, and a limit for one client above the
 * one for all of them together would never apply. Each fails startup instead, with a message that names the key and
 * says what to write.
 *
 * Called from [cz.pizavo.omnisign.moduleWith] alongside the other startup config validators.
 *
 * @param config The `documentRequests` block, or its defaults when `server.yml` has none.
 * @throws IllegalArgumentException When a limit is 0 or less, or `perClient` is more than `total`.
 */
fun validateDocumentRequestsConfig(config: DocumentRequestsConfig) {
	require(config.total >= 1) {
		"documentRequests.total is ${config.total}, which would refuse every document. Set it to the number of " +
			"documents the server may have uploading, waiting and in work at a time, 1 or more."
	}
	require(config.perClient >= 1) {
		"documentRequests.perClient is ${config.perClient}, which would refuse every document. Set it to the number " +
			"of documents one client may have uploading, waiting and in work at a time, 1 or more, or remove it to " +
			"allow each client half of documentRequests.total."
	}
	require(config.perClient <= config.total) {
		"documentRequests.perClient is ${config.perClient}, more than documentRequests.total, which is " +
			"${config.total}. Raise documentRequests.total or lower documentRequests.perClient."
	}
}

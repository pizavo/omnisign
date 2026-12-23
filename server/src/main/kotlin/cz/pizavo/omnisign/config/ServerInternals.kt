package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig

/**
 * This configuration as the server exports it at `GET /api/v1/config/export`, without what
 * describes the server's own host: the PKCS#11 libraries it loads, the proxy of its online
 * requests, and every path on its file system, which would mean nothing on the machine that
 * imports the export.
 *
 * Left out are [GlobalConfig.customPkcs11Libraries], as `GET /api/v1/config/global` leaves them
 * out, and [GlobalConfig.proxy], which `server.yml`'s `outboundProxy` sets; in the global
 * settings and in every profile, the validation settings' paths, as [withoutServerPaths]
 * describes, and every trusted list whose name a list it leaves out uses, as
 * [serverLocalListNames] explains; the trusted-list drafts and the renewal jobs, whose certificate
 * paths, globs and log files name files; and the scheduler's program and log file. The server's
 * `signing.yml` can set none of the last three, which only the desktop app and the CLI keep.
 * Everything else is kept, the certificates the trust store holds travel in the archive beside
 * it, and a timestamp server's password is never written.
 */
fun AppConfig.withoutServerInternals(): AppConfig {
	val leftOut = serverLocalListNames()
	return copy(
		global = global.copy(
			customPkcs11Libraries = emptyList(),
			proxy = null,
			validation = global.validation.withoutServerPaths(leftOut),
		),
		profiles = profiles.mapValues { (_, profile) ->
			profile.copy(validation = profile.validation?.withoutServerPaths(leftOut))
		},
		tlDrafts = emptyMap(),
		renewalJobs = emptyMap(),
		schedulerConfig = schedulerConfig.copy(cliExecutablePath = null, logFilePath = null),
	)
}

/**
 * The names of the trusted lists that the global settings or a profile read from a file on the
 * server, as [isServerLocal] decides.
 *
 * Trusted lists merge by name, the later replacing the earlier: a profile's list replaces the
 * global list of the same name, and a later list in one layer an earlier one. Were only the list
 * read from a file left out, a list it replaced would take effect on the machine that imports the
 * export, one that the global settings or a profile did not trust on the server. Every list of
 * these names, in every layer, is left out, so that each layer trusts less than on the server,
 * never more.
 */
private fun AppConfig.serverLocalListNames(): Set<String> =
	(listOf(global.validation) + profiles.values.mapNotNull { it.validation })
		.flatMap { it.customTrustedLists }
		.filter { it.isServerLocal() }
		.mapTo(mutableSetOf()) { it.name }

/**
 * These validation settings without the paths on the server's file system, and without the
 * trusted lists named in [leftOut].
 *
 * The custom validation policy's file is left out, while the policy type is kept, so that a
 * configuration that validated under a custom policy fails to validate until a policy file is
 * chosen, rather than validating under the default policy. [leftOut] names each trusted list read
 * from a file or verified against a signing certificate in a file, which is left out whole:
 * without that certificate it would be trusted unchecked. A trusted certificate given by its path
 * is left out too; the archive carries it from the trust store.
 */
private fun ValidationConfig.withoutServerPaths(leftOut: Set<String>): ValidationConfig = copy(
	customPolicyPath = null,
	customTrustedLists = customTrustedLists.filterNot { it.name in leftOut },
	trustedCertificates = trustedCertificates.filter { it.path == null },
)

/**
 * Whether this trusted list depends on a file on the server: it names a signing certificate,
 * which is always a path, or its source is not an `http` or `https` URL.
 */
private fun CustomTrustedListConfig.isServerLocal(): Boolean =
	signingCertPath != null || WEB_SCHEMES.none { source.startsWith(it, ignoreCase = true) }

/** The URL schemes of a trusted list the server fetches over the network. */
private val WEB_SCHEMES = listOf("https://", "http://")

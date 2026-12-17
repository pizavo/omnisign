package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.CustomTrustedListConfig
import cz.pizavo.omnisign.domain.model.config.GlobalConfig
import cz.pizavo.omnisign.domain.model.config.ValidationConfig

/**
 * This configuration as the server exports it at `GET /api/v1/config/export`, without what
 * describes the server's own host: the PKCS#11 libraries it loads, and every path on its file
 * system, which would mean nothing on the machine that imports the export.
 *
 * Left out are [GlobalConfig.customPkcs11Libraries], as `GET /api/v1/config/global` leaves them
 * out; in the global settings and in every profile, the validation settings' paths, as
 * [withoutServerPaths] describes, and each global trusted list that a profile replaces with one of
 * those it leaves out, as [shadowedByServerLocal] explains; the trusted-list drafts and the renewal
 * jobs, whose certificate paths, globs and log files name files; and the scheduler's program and
 * log file. The server's `signing.yml` can set none of the last three, which only the desktop app
 * and the CLI keep. Everything else is kept, the certificates the trust store holds travel in the
 * archive beside it, and a timestamp server's password is never written.
 */
fun AppConfig.withoutServerInternals(): AppConfig = copy(
	global = global.copy(
		customPkcs11Libraries = emptyList(),
		validation = global.validation.withoutServerPaths(alsoLeftOut = shadowedByServerLocal()),
	),
	profiles = profiles.mapValues { (_, profile) ->
		profile.copy(validation = profile.validation?.withoutServerPaths())
	},
	tlDrafts = emptyMap(),
	renewalJobs = emptyMap(),
	schedulerConfig = schedulerConfig.copy(cliExecutablePath = null, logFilePath = null),
)

/**
 * The names of the trusted lists that a profile reads from a file on the server, as
 * [isServerLocal] decides.
 *
 * A profile's trusted list replaces the global list of the same name. Were only the profile's list
 * left out, the profile would trust the global list on the machine that imports the export, a list
 * it did not trust on the server. The global list of each of these names is left out too, so that
 * the global settings and the profiles that did not replace it trust less than on the server,
 * never more.
 */
private fun AppConfig.shadowedByServerLocal(): Set<String> =
	profiles.values
		.flatMap { it.validation?.customTrustedLists.orEmpty() }
		.filter { it.isServerLocal() }
		.mapTo(mutableSetOf()) { it.name }

/**
 * These validation settings without the paths on the server's file system, and without the
 * trusted lists named in [alsoLeftOut].
 *
 * The custom validation policy's file is left out, while the policy type is kept, so that a
 * configuration that validated under a custom policy fails to validate until a policy file is
 * chosen, rather than validating under the default policy. A custom trusted list is left out
 * whole when it is read from a file or verified against a signing certificate in a file, as
 * [isServerLocal] decides: without that certificate it would be trusted unchecked. A trusted
 * certificate given by its path is left out too; the archive carries it from the trust store.
 */
private fun ValidationConfig.withoutServerPaths(alsoLeftOut: Set<String> = emptySet()): ValidationConfig = copy(
	customPolicyPath = null,
	customTrustedLists = customTrustedLists.filterNot { it.isServerLocal() || it.name in alsoLeftOut },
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

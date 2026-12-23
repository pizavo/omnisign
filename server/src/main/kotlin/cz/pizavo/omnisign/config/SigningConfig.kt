package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.domain.model.config.GlobalConfig

/**
 * Provider-authored server signing/validation policy, loaded read-only from `signing.yml`.
 *
 * This is the server's equivalent of the desktop "global settings + profiles": it carries
 * everything about how the server signs and validates, while `server.yml` keeps to how the
 * server is exposed and secured. It is a dedicated provider-facing schema rather than a
 * serialization of [cz.pizavo.omnisign.domain.model.config.AppConfig], so it can omit the
 * fields that are meaningless server-side (active profile, trusted-list drafts, renewal
 * jobs, OS scheduler) and is folded into an `AppConfig` by [SigningConfigLoader].
 *
 * The one secret a policy needs, a TSA's HTTP Basic password, is meant to be referenced here
 * rather than written out: `timestampServer.password: "${OMNISIGN_TSA_PASSWORD}"`.
 * [SigningConfigLoader] expands the reference at startup from that variable, from the file
 * `OMNISIGN_TSA_PASSWORD_FILE` names, or from the systemd credential of that name. The OS
 * credential store is no source for it: a `timestampServer.credentialKey`, with which the
 * desktop app and the CLI name an entry there, is rejected at startup.
 *
 * @property global Global signing and validation defaults. Mirrors [GlobalConfig], including
 *   the process-global token/trust knobs (`customPkcs11Libraries`,
 *   `pkcs11ProbeTimeoutSeconds`, `trustedListRefreshIntervalHours`).
 * @property profiles The named profiles, supplied via any combination of [ProfileSources].
 */
data class SigningConfig(
	val global: GlobalConfig = GlobalConfig(),
	val profiles: ProfileSources = ProfileSources(),
)

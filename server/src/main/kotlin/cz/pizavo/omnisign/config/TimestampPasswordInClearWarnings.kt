package cz.pizavo.omnisign.config

import cz.pizavo.omnisign.domain.model.config.AppConfig
import cz.pizavo.omnisign.domain.model.config.service.TimestampServerConfig
import cz.pizavo.omnisign.domain.model.text.shownUrl

/**
 * The startup warnings for the timestamp servers of [signingConfig] that receive their password in
 * clear text, as [TimestampServerConfig.sendsPasswordInClear] decides: one for the global default's
 * and one for each profile's own, in declaration order. A profile without a timestamp server of its
 * own uses the global one and adds no warning of its own.
 *
 * Nothing is refused: a TSA reachable only over plain http still timestamps, and the warning tells
 * the operator at startup that its HTTP Basic password crosses the network unencrypted. It shows the URL
 * without the credentials it may hold ([shownUrl]).
 *
 * @param signingConfig Provider signing policy (global default + named profiles) from `signing.yml`.
 * @return One message for each such timestamp server, empty when there is none.
 */
fun timestampPasswordInClearWarnings(signingConfig: AppConfig): List<String> {
	val servers = listOf("the global default" to signingConfig.global.timestampServer) +
		signingConfig.profiles.map { (name, profile) -> "profile '$name'" to profile.timestampServer }
	return servers.mapNotNull { (target, server) ->
		server?.takeIf { it.sendsPasswordInClear() }?.let {
			"⚠️  The timestamp server of $target, ${shownUrl(it.url.trim())}, is reached over plain http, so the " +
				"password of '${it.username}' goes over the network in clear text with every timestamp " +
				"request. Use an https URL in signing.yml if the server offers one."
		}
	}
}

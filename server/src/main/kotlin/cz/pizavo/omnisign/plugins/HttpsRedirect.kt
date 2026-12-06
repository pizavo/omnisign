package cz.pizavo.omnisign.plugins

import cz.pizavo.omnisign.api.routes.HEALTH_PATH
import cz.pizavo.omnisign.config.ServerConfig
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.httpsredirect.*
import io.ktor.server.request.*

/**
 * The methods of a health probe, the only requests that plain HTTP answers under direct TLS.
 */
private val HEALTH_PROBE_METHODS = setOf(HttpMethod.Get, HttpMethod.Head)

/**
 * Install Ktor [HttpsRedirect] plugin when TLS is configured and reverse-proxy mode is
 * inactive.
 *
 * The server then also listens for plain HTTP on `listen.port`. Every request arriving
 * there is redirected to the same URL over HTTPS on the TLS port with a
 * `301 Moved Permanently` status, except a `GET` or `HEAD` request for [HEALTH_PATH]
 * itself, which is answered, so a health probe such as the container image's
 * `HEALTHCHECK` needs no TLS.
 * The plugin acts in Ktor's `Plugins` phase, before CORS, rate limiting and
 * authentication, which act in the later `Validators` phase, so nothing else is answered
 * over plain HTTP whatever order they are installed in. When running behind a reverse proxy
 * (`proxy.enabled: true`), the proxy is expected to handle HTTPS enforcement so this
 * plugin is skipped.
 *
 * @param serverConfig Server configuration used to determine TLS and proxy settings.
 */
fun Application.configureHttpsRedirect(serverConfig: ServerConfig) {
	if (serverConfig.proxy?.enabled == true) return
	val tls = serverConfig.tls ?: return

	install(HttpsRedirect) {
		sslPort = tls.port
		permanentRedirect = true
		exclude { call -> call.request.path() == HEALTH_PATH && call.request.local.method in HEALTH_PROBE_METHODS }
	}
}

package cz.pizavo.omnisign.data.repository

import org.apache.hc.client5.http.auth.AuthenticationException

/**
 * A request failed because its proxy refused [ProxyLogin], now or less than [ProxyLoginGuard.PAUSE]
 * ago, or because an answer said so that may have come from a server. HttpClient hands the message on
 * to DSS, whose exception names it as the reason.
 *
 * @param login The login that was refused, of which the message names all but the password.
 * @param mayBeRelayed Whether the server the request went to may have sent the refusal, which the
 *   message then says.
 */
class ProxyLoginRefusedException(login: ProxyLogin, mayBeRelayed: Boolean = false) : AuthenticationException(
	if (mayBeRelayed) {
		"An answer that came through the proxy ${login.hostAndPort()} says that it refused the username and " +
				"password of '${login.username}'. The server the request went to can send such an answer as well, so " +
				"they are not sent with downloads of issuer certificates over http until the proxy has taken them " +
				"for another request, for ${ProxyLoginGuard.PAUSE.inWholeMinutes} minutes at most"
	} else {
		"The proxy ${login.hostAndPort()} refused the username and password of '${login.username}'. They are not " +
				"sent again until ${ProxyLoginGuard.PAUSE.inWholeMinutes} minutes after the refusal, so that " +
				"repeated attempts do not lock the account"
	}
)

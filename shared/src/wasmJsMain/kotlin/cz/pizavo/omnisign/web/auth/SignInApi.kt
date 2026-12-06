package cz.pizavo.omnisign.web.auth

import cz.pizavo.omnisign.api.model.responses.CapabilitiesResponse

/**
 * The [WebAuthApi] the web app signs in through, set up for the server whose [capabilities] it read at
 * boot, or `null` when that server requires no sign-in or the boot could not read them.
 *
 * The API sends its sign-in requests with the browser's cookies exactly when the server reports that
 * its CORS settings allow them ([CapabilitiesResponse.corsAllowsCredentials]). Only then does a browser
 * keep the refresh cookie that a server on another origin sets, send it back, and hand the app the
 * answers; from a server that does not allow them, it would refuse the app every credentialed answer.
 *
 * @param capabilities What the server reported at boot, or `null` when it could not be asked.
 * @param api Supplies the app's [WebAuthApi]; called only when the server requires a sign-in.
 */
fun signInApi(capabilities: CapabilitiesResponse?, api: () -> WebAuthApi): WebAuthApi? =
    if (capabilities?.authEnabled == true) {
        api().apply { sendCookies = capabilities.corsAllowsCredentials }
    } else {
        null
    }

package cz.pizavo.omnisign.api.model.responses

import cz.pizavo.omnisign.branding.PRODUCT_NAME
import kotlinx.serialization.Serializable

/**
 * Response for `GET /api/v1/capabilities` describing which operations and
 * configuration profiles the server exposes.
 *
 * A web frontend uses this to dynamically show or hide UI features, including
 * whether to present the SSO login prompt ([authEnabled]).
 *
 * Lives in `shared/commonMain` so the server (producing the response) and any
 * client (deserializing it) reference the exact same type. No platform-specific
 * dependencies — pure data carrier.
 *
 * @property allowedOperations Names of the enabled `AllowedOperation` entries
 *   on the server (e.g. `"VALIDATE"`, `"TIMESTAMP"`, `"SIGN"`).
 * @property profiles Names of the available configuration profiles on the
 *   server. Empty when the caller is unauthenticated and the server has auth
 *   enabled (to avoid leaking internal profile names).
 * @property maxFileSize Maximum upload file size in bytes.
 * @property authEnabled Whether the server requires JWT authentication. The
 *   frontend should redirect unauthenticated users to `/auth/login` when this
 *   is `true`.
 * @property organizationName Optional deploy-time branding label of the operator running this
 *   server (e.g. `"Microsoft"`), set via the server's `organizationName` config; `null` when the
 *   operator set none. A client composes it with its own frontend-deployer label (if any) and the
 *   fixed [poweredBy] product name into the displayed title.
 * @property poweredBy The fixed OmniSign product name ([PRODUCT_NAME]), always present so that even an
 *   API-only consumer surfaces the OmniSign attribution. Not configurable.
 * @property corsAllowsCredentials Whether the server's CORS settings let a browser app on another
 *   origin send cookies and read the answers to requests that carry them (`cors.allowCredentials`).
 *   Only then does the web app send its requests to `/auth/exchange`, `/auth/refresh` and
 *   `/auth/logout` with the browser's cookies, so that the refresh cookie lets a reload resume the
 *   session: a browser refuses a credentialed answer from a server that does not allow it. `false`
 *   from a server that does not report it.
 */
@Serializable
data class CapabilitiesResponse(
    val allowedOperations: List<String>,
    val profiles: List<String>,
    val maxFileSize: Long,
    val authEnabled: Boolean,
    val organizationName: String? = null,
    val poweredBy: String = PRODUCT_NAME,
    val corsAllowsCredentials: Boolean = false,
)

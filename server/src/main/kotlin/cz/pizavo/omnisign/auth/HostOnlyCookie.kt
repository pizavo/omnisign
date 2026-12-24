package cz.pizavo.omnisign.auth

/**
 * Path of the server's own cookies: the root, which the `__Host-` prefix of [hostOnlyCookieName]
 * requires. Without the prefix, over plain HTTP, the path is the same.
 */
internal const val HOST_ONLY_COOKIE_PATH = "/"

/**
 * Name prefix a browser accepts only on a cookie the host itself set, with `Secure`, on `Path=/` and
 * without `Domain`.
 */
private const val HOST_ONLY_COOKIE_PREFIX = "__Host-"

/**
 * Name the server's cookie [name] goes by: after the prefix `__Host-` when it is [secure], and
 * unchanged when it is not.
 *
 * A browser accepts a cookie whose name starts with `__Host-` only from the host itself, with
 * `Secure`, on [HOST_ONLY_COOKIE_PATH] and without `Domain`. Another host under the same parent
 * domain, such as a site on a sibling subdomain, can set a cookie for the whole domain, but not one
 * of that name. So whoever reads a [secure] cookie by this name, and by no other, reads what this
 * host set. The prefix needs `Secure`, so a server reached over plain HTTP, as in development, names
 * its cookies without it, and there nothing tells its own cookies from planted ones.
 *
 * @param name The cookie's name without the prefix.
 * @param secure Whether the cookie is set with `Secure`.
 */
internal fun hostOnlyCookieName(name: String, secure: Boolean): String =
    (if (secure) HOST_ONLY_COOKIE_PREFIX else "") + name

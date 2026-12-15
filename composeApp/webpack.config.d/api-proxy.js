/*
 * Forwards `/api/*` and `/auth/*` from the webpack-dev-server origin
 * (http://localhost:8080) to the OmniSign Ktor server, so that a build made
 * without OMNISIGN_SERVER_URL, which calls its own origin, reaches the server
 * both for its API calls and to sign in. This is what a reverse proxy does in
 * a same-origin deployment: it serves the bundle and passes the server's two
 * prefixes, `/api/v1` and `/auth`, through to it, as the server itself has no
 * route for static files.
 *
 * Override the target with the OMNISIGN_DEV_API_TARGET environment variable
 * when the Ktor server is bound to a non-default port or host.
 */
const apiTarget = process.env.OMNISIGN_DEV_API_TARGET || "http://localhost:18080";

if (config.devServer) {
    config.devServer.proxy = config.devServer.proxy || [];
    config.devServer.proxy.push({
        context: ["/api", "/auth"],
        target: apiTarget,
        changeOrigin: true,
    });
}

# OmniSign web (Compose Multiplatform / Wasm) — static bundle served by nginx.
#
# Mirrors server/Dockerfile's "copy a pre-built artifact" approach: the Wasm
# distribution must already be built (on the host or in CI) before this image is
# built, exactly as the server image copies a pre-built fat JAR rather than
# compiling inside the container.
#
#   ./gradlew :composeApp:wasmJsBrowserDistribution
#   docker build -f composeApp/Dockerfile -t omnisign-web .   # build context = repo root
#
# The app reads the server's address from web-config.json as it loads, so one image
# fits every deployment. Mount a file such as {"serverUrl": "https://sign.example.org"}
# next to index.html, readable by every user:
#
#   docker run -p 8080:8080 \
#     -v "$PWD/web-config.json:/usr/share/nginx/html/web-config.json:ro" omnisign-web
#
# Without the file, or without a serverUrl in it, the app falls back to the address that
# the OMNISIGN_SERVER_URL environment variable held when the Wasm distribution was built
# (see composeApp/build.gradle.kts -> generateBuildConfig). By default that is empty, which
# means "same origin": a reverse proxy then has to serve this image and the server's
# /api/v1 and /auth routes under one address.
#
# The unprivileged nginx image runs as a non-root user (uid 101) and listens on
# 8080, matching the non-root security posture of server/Dockerfile. The tag names
# nginx's minor version, so a rebuild cannot move the image to another one unseen.
# Dependabot proposes each new minor version; the patch releases come with a
# rebuild that looks for a newer base image: docker build --pull.
FROM nginxinc/nginx-unprivileged:1.31-alpine

# Server block tuned for a Wasm single-page app: forces the application/wasm media
# type, enables gzip, and sets cache headers. Dropped into conf.d, which the base
# image's nginx.conf includes inside its http block.
COPY composeApp/nginx.conf /etc/nginx/conf.d/default.conf

# The security headers the server block includes: no framing by other sites, no guessing of
# media types.
COPY composeApp/nginx-security-headers.conf /etc/nginx/security-headers.conf

# Takes the IPv6 listener out of the server block where the container has no IPv6. The base
# image's entrypoint runs the scripts of this directory in the order of their numbers; this
# one comes after those of the base image that write the server block.
COPY --chmod=755 composeApp/nginx-ipv6-listener.sh /docker-entrypoint.d/40-ipv6-listener.sh

# The pre-built Wasm distribution: index.html, composeApp.js, hashed *.wasm,
# composeResources/, mupdf-shim.js, styles.css, omnisign-logo.png.
COPY composeApp/build/dist/wasmJs/productionExecutable/ /usr/share/nginx/html/

EXPOSE 8080

# By address, since wget tries only the first one of localhost, which can be the IPv6 one.
HEALTHCHECK --interval=30s --timeout=5s --start-period=5s --retries=3 \
  CMD wget -qO- http://127.0.0.1:8080/healthz || exit 1

FROM eclipse-temurin:25-jre-alpine

WORKDIR /app

RUN addgroup -S omnisign && adduser -S -H -h /app/data -G omnisign omnisign

COPY server/build/libs/*-all.jar app.jar

# Pre-create the writable runtime directories and hand them to the non-root user. /app
# itself stays root-owned, so the server (running as omnisign) cannot create them on its own.
# So does app.jar, which the server only reads: code running as omnisign cannot replace it.
#  - /app/config: operator-supplied server.yml / signing.yml / source cert files.
#  - /app/trusted-certs: the trust store reconciled at boot from signing.yml
#    (content-addressed DER files + a CBOR index). This is where the default relative
#    trustStoreDir resolves under WORKDIR /app, so the store works with no server.yml change.
#  - /app/data: the omnisign user's home, which holds its per-user state (see ENV HOME below).
RUN mkdir -p /app/config /app/trusted-certs /app/data \
 && chown omnisign:omnisign /app/config /app/trusted-certs /app/data

USER omnisign

ENV OMNISIGN_SERVER_CONFIG=/app/config/server.yml

# The server's per-user state — the refresh-token / PKCE SQLite database, the PKCS#11 drop
# directory and the trusted-list cache — resolves under the JVM's user.home
# (~/.config/omnisign/..., ~/.cache/omnisign/...). Java takes user.home from the passwd entry
# of the UID it runs as, and falls back to $HOME only when that UID has no entry or the
# entry's home is shorter than two characters. The omnisign user is therefore created with
# /app/data as its home, and HOME names the same directory for a UID without an entry, such
# as most given with `docker run --user`, so the state lands on a writable, persistent volume
# and survives container recreation.
ENV HOME=/app/data

# Persist operator config, the reconciled trust store, and per-user state across restarts.
VOLUME ["/app/config", "/app/trusted-certs", "/app/data"]

EXPOSE 18080
EXPOSE 18443

HEALTHCHECK --interval=30s --timeout=5s --start-period=10s --retries=3 \
  CMD wget -qO- http://localhost:18080/api/v1/health || exit 1

ENTRYPOINT ["java", "--enable-native-access=ALL-UNNAMED", "-jar", "app.jar"]

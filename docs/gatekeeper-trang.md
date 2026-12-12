# Gatekeeper - Trang

## Contract and scope

Client -> Nginx (edge + private) -> backend1/backend2 (private) -> PostgreSQL (private).
The private network remains `internal: true`. Only Nginx publishes an application port.
No CQRS, queue, auth rate-limit or export changes are included in this change.

The normalized URI must begin with the exact, case-sensitive `/api/v1/` prefix.
`/api/v1` (no trailing slash), `/api/v10/`, Swagger, and all other routes return 404.
`/api/v1/` itself is forwarded; its final response belongs to the backend.
Nginx normalizes percent encoding, duplicate slashes and dot segments before matching.
Share paths retain redacted access logs and location-scoped error-log suppression,
including mixed-case `shares` after the exact API prefix. Malformed requests rejected
before location selection retain the known native error-log limitation; the existing
verifier reports any observed synthetic-token leak as failure, not success.

## Headers and body sizes

Nginx owns `X-Content-Type-Options: nosniff` and `X-Frame-Options: DENY` on all
response statuses using `always`. DENY prevents embedding the REST API in frames.
Upstream versions of these headers and HSTS are hidden to avoid duplicate/conflicting values.
No child location defines `add_header`, preserving server-level inheritance.
HTTP never emits HSTS, even when a client spoofs `X-Forwarded-Proto: https`.
Forwarded headers are overwritten as before. POST replay is not enabled:
`proxy_next_upstream` does not opt into `non_idempotent`.

Nginx keeps `client_max_body_size 8m` (8 MiB raw body). The backend defaults to 8MB
raw body; `DiagramData.MAX_BYTES` still validates 2 MiB of diagram JSON separately.
Envelope and escaping consume additional bytes, so do not reduce the raw cap to 2 MiB.
Some extremely escaped payloads may still exceed the 8 MiB transport cap.

## Optional HTTPS

Default Compose is HTTP on loopback. To terminate TLS at this Nginx, supply a trusted
certificate and key outside the repo and set `TLS_CERT_FILE`, `TLS_KEY_FILE`, and
optionally `LB_TLS_PORT=8443` in the private env file. Do not commit the private key.

```powershell
docker compose --env-file <private-env> -f deploy/multi-instance/compose.yml -f deploy/multi-instance/compose.tls.yml config --quiet
docker compose --env-file <private-env> -f deploy/multi-instance/compose.yml -f deploy/multi-instance/compose.tls.yml up -d
curl.exe -I https://<certificate-hostname>:8443/api/v1/health
```

The overlay adds port 443 and mounts a TLS listener snippet into the existing server.
HTTPS responses emit `Strict-Transport-Security: max-age=31536000`; HTTP does not.
No `includeSubDomains` or preload commitment is made. HTTP remains available for local
health checks; production HTTP-to-HTTPS redirect policy must be agreed for its hostname.
If TLS terminates at another proxy, configure HSTS at that trusted TLS terminator;
this HTTP configuration intentionally does not trust arbitrary forwarded-proto headers.

## Team integration

Phong: Prometheus must scrape `http://backend1:8080/actuator/prometheus` and backend2
directly from private with the monitoring token, never through Nginx. Tokens stay out of
Nginx. No monitoring services are added or altered here. The current main has none.
Swagger is internal: use the Docker network (or a controlled development-only tunnel),
not a permanent backend port publication. For example, from an already available curl
image on the private network, request `http://backend1:8080/v3/api-docs`.
The API endpoints and OPTIONS requests retain their original backend handling.

## Verification and rollback

```powershell
python scripts/gatekeeper/verify.py --output D:/Trang/gatekeeper-check
python -m unittest discover -s scripts/nginx-log-security -p test_verify.py
python scripts/nginx-log-security/verify.py --output D:/Trang/gatekeeper-log-check
```

The Gatekeeper verifier uses a unique Docker network, synthetic backends, loopback
ephemeral ports and generated test-only certificates. It removes only resources it
created, never existing volumes or other projects. It checks the effective Compose
model using synthetic environment values without displaying real secrets.
Fake-backend tests do not verify application authentication, domain validation or DB.
Results explicitly distinguish NOT_RUN from PASS. Runtime requires a working Docker engine.

Rollback only these Gatekeeper changes after reviewing `git diff`; do not use a global
reset/clean. Restore nginx.conf and the small verifier regex change from the external
before/ backup; remove the optional TLS overlay/listener and new Gatekeeper docs/test
only after verifying they contain no later work. Revalidate nginx before reloading.
Existing uncommitted user documents must remain untouched.

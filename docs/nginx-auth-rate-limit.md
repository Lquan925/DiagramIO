# Nginx auth rate limit - Trang

## Default policy

`deploy/multi-instance/nginx.conf` defines `auth_per_ip:10m` at `5r/s`, with
`burst=10 nodelay` and `limit_req_status 429`. A cold key can admit approximately
one initial request plus ten excess requests immediately; the excess budget drains
at five requests/second. This is a leaky bucket, not a fixed one-second window.
`nodelay` avoids holding login requests in a delay queue. It is a coarse flood guard;
the backend's stricter authentication rate limits remain responsible for their policy.
The 10 MiB zone is shared across all workers in ONE Nginx instance. Multiple Nginx
containers have independent budgets; adding replicas multiplies the possible aggregate
allowance unless a separate shared edge limiter is deployed.

`map $uri $auth_limit_key` matches normalized `/api/v1/auth`, `/api/v1/auth/` and
descendants, including mixed-case `auth` and semicolon path parameters as a defensive
superset of backend auth routes. The `/api/v1/` prefix is case-sensitive, as required by
Gatekeeper. `/api/v1/authentication` is NOT an auth route. Encoded characters, repeated
slashes and dot segments are normalized by Nginx for selection, while proxy_pass with
no URI retains the original path/query when forwarding. The backend decides whether
a path/method exists; the edge does not create new authentication endpoints.

OPTIONS uses an empty key, does not consume the budget and is forwarded for existing
CORS handling. All other methods on auth paths share ONE per-IP budget across endpoints
and HTTP/HTTPS. Non-auth routes have empty keys and are unaffected by this limiter.
No fixed Retry-After is fabricated because the exact wait depends on concurrent traffic.
429 keeps server-level nosniff/DENY and HSTS only for HTTPS. The body is Nginx's normal
429 response, not the backend JSON error contract. Access logs add `limit=$limit_req_status`
so an edge `REJECTED` can be distinguished from a backend 429 (`PASSED` at the edge).
The access log still excludes query strings, authorization headers, bodies and share tokens.

## Client-IP trust boundary

The present topology exposes Nginx directly. Key input is `$binary_remote_addr`, not
`X-Forwarded-For`, `X-Real-IP`, JWT or credentials. Nginx overwrites forwarded headers
for the backend as before. Changing client-supplied IP headers cannot obtain a new budget.
Clients sharing a NAT/proxy IP share the same budget; Docker Desktop may present a
host-side source through a gateway IP as well. The test does NOT claim per-person identity.

If a load balancer is later added, first agree its exact trusted source CIDRs, prevent
direct untrusted bypass to Nginx and confirm how it sanitizes forwarded headers. Only
then configure real_ip_header and narrowly scoped set_real_ip_from; never trust
0.0.0.0/0 or ::/0. TLS termination/HSTS remains as described in gatekeeper-trang.md.

## Normal operation and tuning

This is static Nginx configuration. No envsubst or additional Nginx environment variables
are used. Backend RATE_LIMIT_AUTH_* variables DO NOT configure this edge limiter.
Find the exact directives using:

```powershell
Select-String -Path deploy/multi-instance/nginx.conf -Pattern 'limit_req_zone|limit_req zone=auth_per_ip|limit_req_status'
```

Tune only `rate=5r/s` in limit_req_zone and `burst=10` in the server limit_req directive.
Keep nodelay, the scoped key maps, 429 status, headers and proxy directives intact.
Back up the current file OUTSIDE the repo before tuning. From the repo, validate and
reload the already running deployment (replace <private-env> with your own env file):

```powershell
docker compose --env-file <private-env> -f deploy/multi-instance/compose.yml config --quiet
docker compose --env-file <private-env> -f deploy/multi-instance/compose.yml exec nginx nginx -t
docker compose --env-file <private-env> -f deploy/multi-instance/compose.yml exec nginx nginx -s reload
```

Include `-f deploy/multi-instance/compose.tls.yml` when operating the TLS deployment.
Do not reload if nginx -t fails. Keep private env content and expanded secret values
out of output. If changing the zone rate/size for an experiment, use an isolated test
project or a planned Nginx recreate; do not assume an in-place reload resets existing
bucket state or applies every shared-zone change on every Nginx build.

## Phong's backend experiment (explicit non-default mode)

The normal edge guard stays enabled by default. For an isolated experiment, copy the
Nginx config OUTSIDE the repo, explicitly raise the zone to e.g. `rate=1000r/s` and
`burst=1000 nodelay`, and mount that copy into Nginx with a separate test Compose override
and project name. Select limits above the planned offered load and inspect edge
`limit=REJECTED` counts; raise them if they still prevent the intended backend load.
This example is a test setting, not a safe production default or a guarantee for all loads.
Alternatively run the load generator only on private and address backend directly;
do not publish backend ports to the host. Phong must control backend auth throttling too
when intentionally reaching BCrypt Bulkhead. Record BOTH edge and backend limits.
After the run remove the test override and restore the standard config; verify with
nginx -t and check headers/routing again. Do not change a live production stack for this.

## Repeatable tests and rollback

```powershell
python scripts/nginx-rate-limit/verify.py --output D:/Trang/rate-limit-check-new
python scripts/gatekeeper/verify.py --output D:/Trang/gatekeeper-regression-new
python -m unittest discover -s scripts/nginx-log-security -p test_verify.py
python scripts/nginx-log-security/verify.py --output D:/Trang/log-regression-new
```

Requires Docker and Python with cryptography for test-only certificates. The rate-limit
verifier uses the production config with two explicit workers in its isolated fixture,
records that deviation, and uses backend counters plus unique request IDs to prove
rejected requests are absent upstream. It preserves production rate/burst/maps/proxy
settings. Certificates are verified against the generated test CA/cert, never ignored.
Only its unique containers/networks are removed; no existing volumes or stacks are touched.
No real credentials are used. Tests do not measure actual BCrypt/DB savings.

To roll back this step only, restore nginx.conf from this step's external before/ backup,
which ALREADY includes Gatekeeper. Do not restore from Git HEAD because Gatekeeper is
still uncommitted. Remove only this rate-limit guide/test if no subsequent edits depend
on them. Run nginx -t before reload. Do not reset/clean the repository or undo Gatekeeper.

### Example isolated override for Phong

From the repo root, create a new folder outside the repo (choose a new name if it exists).
Copy nginx.conf to that folder and change ONLY the two rate/burst values described above.
For example, save the following as `D:/Trang/phong-limit-test/compose.override.yml`:

```yaml
services:
  nginx:
    volumes:
      - 'D:/Trang/phong-limit-test/nginx.conf:/etc/nginx/nginx.conf:ro'
```

Put a test-only `LB_PORT=18089` (and the required test secrets) in a private test env file,
then validate and start a separate project explicitly:

```powershell
docker compose --env-file <test-private-env> -p diagramio-phong-limit-test -f deploy/multi-instance/compose.yml -f D:/Trang/phong-limit-test/compose.override.yml config --quiet
docker compose --env-file <test-private-env> -p diagramio-phong-limit-test -f deploy/multi-instance/compose.yml -f D:/Trang/phong-limit-test/compose.override.yml up -d
docker compose --env-file <test-private-env> -p diagramio-phong-limit-test -f deploy/multi-instance/compose.yml -f D:/Trang/phong-limit-test/compose.override.yml exec nginx nginx -t
```

Check no existing process uses 18089. Existing shell environment values override env-file
values, so verify the resolved port without printing secrets. The override replaces the
volume at the existing /etc/nginx/nginx.conf target; it does not modify the default config.
Do not use a normal user's account or production data for the flood. Stop/remove only
this explicit test project when done; do not delete its volumes unless separately intended.
This optional full-app experiment was documented, not run as part of the fake-backend test.

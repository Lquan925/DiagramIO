# Redis Streams Queue - Trang, Má»‘c 1

## Scope and proposed contract

Broker only. This contract is a PROPOSAL pending agreement with Máº¡nh/Phong, not a
team-approved API. Stream `diagramio:queue:exports:v1`, group `export-workers-v1`.
Consumers: `<service>-<instance-uuid>-<process-uuid>`; never reuse a live consumer name.
Use UUID jobId, immutable snapshot reference; suggested fields:

```json
{"schemaVersion":"1","jobId":"<uuid>","diagramId":"<uuid>","snapshotRef":"<immutable-reference>"}
```

No JWT/password, presigned URL or full diagram payload. `jobId` refers to a future
durable job record. Snapshot availability/lifetime must be agreed before exports.
Cache uses a separate namespace such as `diagramio:cache:*`, preferably a separate
Redis service. This dedicated queue broker must not use cache eviction or FLUSHDB/
FLUSHALL. Namespace alone does not protect data from administrative commands.

## Start and health

First create a private file OUTSIDE the repository containing exactly 64 random hex
characters (256 random bits). Set REDIS_QUEUE_PASSWORD_FILE to its absolute path in
your private env file. Do not print/commit the content. PowerShell 7 example:

```powershell
$queueSecret = [Convert]::ToHexString([Security.Cryptography.RandomNumberGenerator]::GetBytes(32))
[IO.File]::WriteAllText('D:/Trang/private/redis-queue-password.txt', $queueSecret)
Remove-Variable queueSecret
```

Create the private directory first and restrict access to your account. Do not overwrite
an existing password file: rotation requires coordinated clients and broker restart.
The startup script validates hex format and writes a mode-600 transient auth config;
the password is not in command arguments, Git or Nginx. Protected mode remains enabled.
Full Compose now requires this secret path even when validating other services.


From repo root (Docker CLI on PATH):

```powershell
docker compose --env-file <private-env> -f deploy/multi-instance/compose.yml config --quiet
docker compose --env-file <private-env> -f deploy/multi-instance/compose.yml up -d redis-queue
docker compose --env-file <private-env> -f deploy/multi-instance/compose.yml ps redis-queue
docker compose --env-file <private-env> -f deploy/multi-instance/compose.yml exec redis-queue sh -c 'REDISCLI_AUTH=$(cat /run/secrets/redis_queue_password) redis-cli ping'
python scripts/queue-infrastructure/verify.py --output D:/Trang/KTPM-queue-check-new
```

`redis-queue:6379` is private-only, no ports published. Nginx receives no Redis secret.
Private peers must authenticate using the mounted secret. Future clients need their
own controlled secret mounts and must avoid logging credentials. This is shared-password
authentication, not per-client ACL least privilege or network TLS; those remain deployment
hardening decisions. Do not expose this broker outside its private network.
Image is pinned to redis:7.4.2-alpine (tag, not immutable digest); patch maintenance
requires deliberate update and rerunning verification, not a floating latest tag.

## Delivery, ACK and recovery

Create group idempotently: `XGROUP CREATE <stream> <group> 0 MKSTREAM`; tolerate only
BUSYGROUP on repeat. Start at 0 so pre-existing messages are not skipped.
XADD adds a message; XREADGROUP GROUP <group> <unique-consumer> COUNT <n> STREAMS
<stream> > reads new messages and creates pending entries. ACK only AFTER the future
job result is durably recorded or retry responsibility durably transferred.
XACK removes a pending entry, not the stream entry itself.

Consumer process restart does NOT restart Redis. Its unACKed messages remain pending,
not automatically available through `>`. A new consumer uses XAUTOCLAIM after an idle
threshold greater than expected job duration/lease, scans the returned cursor and
reclaims abandoned entries. Test uses 200ms only for synthetic work; not a production
lease. Delivery is at least once: business Worker must be idempotent by jobId and
coordinate ownership. Do not delete consumers with pending work or trim/delete entries
before group delivery/ACK/retention obligations are met. Retention/DLQ policy is pending.

Redis restart reloads stream/group/PEL from persistence. Keep redis_queue_data attached;
recreate without volume reuse loses that state. Inspect XPENDING and reclaim old work;
read fresh work with `>`. Do not flush or indiscriminately trim the stream.

## Persistence and resource limits

AOF on, appendfsync everysec, no-appendfsync-on-rewrite no; standalone RDB snapshots
disabled, AOF rewrite may use an RDB preamble. Graceful stop has 30s budget. This is
not replication/HA and not a guarantee against every power loss, disk failure or
corruption. Everysec may lose roughly the most recent second of writes on a crash,
potentially more under OS/storage delays; backups/restore must be planned separately.
Verifier tests graceful Redis restart/recreate, not power-loss durability.

Redis dataset maxmemory=256mb, noeviction; container memory 512m, CPU .50 by default.
Overhead/AOF rewrite/fork can exceed maxmemory and headroom must be monitored/tuned.
Noeviction rejects writes at memory pressure rather than silently evicting queue data;
container OOM/disk-full remain risks. API must not return accepted when publish fails.
Volume can grow without bound absent agreed retention and disk monitoring.

## Team integration and remaining work

Máº¡nh: cache namespace separate; never flush/evict queue. Use a separate cache Redis
when cache eviction/resource policies conflict (recommended; queue service already named
redis-queue). Phong: queue failure differs from cache failure. Reading PostgreSQL as
cache fallback does not publish messages; queue needs explicit failure/retry/outbox and
health semantics. Health PING here only proves Redis is responsive, not export readiness.

Still pending: durable job storage/API, publish consistency/outbox, Worker business
logic, ownership/idempotency/retry/DLQ, snapshot/renderer/MinIO, resilience/health adapters,
retention and operational monitoring. Existing backend services are not wired to Redis
or made dependent on it in this infrastructure-only step. Full Má»‘c 1 also depends on
the group's PostgreSQL replica, MinIO and monitoring integration.

## Verification safety and limits

Verifier resolves the actual Compose config using synthetic env values and no real env
file; starts only redis-queue under a unique project/volume, with the production config.
It tests PING/health, idempotent group creation, schema roundtrip, PEL/ACK, disposable
consumer death and reclaim, graceful Redis restart and force-recreate on the same volume.
It removes only that project's labeled containers/network/volume, never the live stack.
All subprocesses and waits have timeouts; PASS/FAIL/NOT_RUN and exit codes 0/1/2.
Not tested: host crash, hard kill, disk failure, HA, full application/export flow or load.
Rollback only this step's Compose/env additions plus queue config/docs/verifier after
review; preserve all earlier Gatekeeper/rate-limit/TLS work and existing data volumes.

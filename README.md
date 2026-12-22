# Social Guardrails API

A Java 17 / Spring Boot 4 backend for a social feed with synthetic bot activity. It demonstrates atomic Redis guardrails, a PostgreSQL transactional outbox, crash recovery, bounded scheduled work, and at-least-once notification processing. Notification delivery is **simulated by structured application logging**; no external push provider is connected.

## Problem and behavior

A bot can comment on a post only while the post has fewer than 100 committed bot comments, the same bot has not commented to the post's author in the last 10 minutes, and the bot is below its configured sliding-window activity limit. Concurrent requests must not pass a stale check together. A committed comment must create a notification event even if Redis is unavailable afterward. Scheduled demo traffic must not scan entire tables or run concurrently across instances.

## Technology

Java 17, Spring Boot 4, Spring MVC, Spring Data JPA, PostgreSQL 16, Redis 7 with Lua, Flyway, Micrometer/Prometheus, Maven, Docker Compose, and Python 3 standard library for the load script.

## Architecture

```mermaid
flowchart LR
  Client --> API[REST controllers]
  Demo[Optional bot scheduler] --> APIService[Comment service]
  API --> APIService
  APIService --> Writer[Transactional comment writer]
  Writer --> Quota[(PostgreSQL quota row)]
  Writer --> Lua[Redis reservation Lua]
  Writer --> Comments[(PostgreSQL comments)]
  Writer --> Outbox[(PostgreSQL outbox)]
  Recovery[Reservation recovery] --> Quota
  Recovery --> Lua
  Recovery --> Comments
  Publisher[Outbox publisher] --> Outbox
  Publisher --> Queue[(Redis notification queue)]
  Worker[Notification worker] --> Queue
  Worker --> Delivery[Simulated log sink]
  Worker --> History[(PostgreSQL delivery history)]
```

```mermaid
sequenceDiagram
  participant C as Client
  participant S as CommentService
  participant DB as PostgreSQL
  participant R as Redis
  C->>S: POST /api/posts/{id}/comments
  S->>DB: Validate post, parent, author
  S->>DB: Begin transaction; lock post_bot_quota row
  S->>R: Lua validate and reserve
  R-->>S: reservation UUID or rejection
  S->>DB: Insert comment and outbox event; update quota
  DB-->>S: Commit
  S->>R: Finalize reservation (best effort)
  S-->>C: 200 or 429
  Note over S,DB: If commit fails, compensate Redis reservation
```

```mermaid
sequenceDiagram
  participant P as OutboxPublisher
  participant DB as PostgreSQL
  participant R as Redis
  participant W as NotificationWorker
  participant L as Log sink
  P->>DB: Claim due rows with FOR UPDATE SKIP LOCKED
  P->>R: Lua enqueue by stable event UUID
  P->>DB: Mark PUBLISHED
  W->>R: Lua claim with visibility deadline
  W->>L: Simulated delivery or summary
  W->>DB: Record delivery time
  W->>R: ACK or retry/dead-letter
```

## Data model and migrations

Flyway V1 creates the base schema for a fresh database. An existing six-table database is baselined at V1, then receives the additive V2–V4 migrations. Hibernate validates the resulting schema; it does not recreate it.

```mermaid
erDiagram
  AUTHOR ||--o| USERS : subtype
  AUTHOR ||--o| BOTS : subtype
  USERS ||--o{ POSTS : writes
  POSTS ||--o{ COMMENTS : contains
  AUTHOR ||--o{ COMMENTS : writes
  POSTS ||--o{ LIKES : receives
  POSTS ||--o| POST_BOT_QUOTA : limits
  COMMENTS ||--o| NOTIFICATION_OUTBOX : emits
  USERS ||--o| NOTIFICATION_DELIVERY : last-delivery
```

`post_bot_quota.committed_count` is the durable lifetime count. Its row is locked with `FOR UPDATE` before a bot reservation, serializing bot writes to one post and preventing a Redis restart from allowing a 101st committed comment. `comments.reservation_id` is a unique durable receipt. The outbox stores event UUID, status, attempts, next attempt, lease token/deadline, failure reason, and processing time. Indexes support post/comment lookups, keyset post scans, and due outbox claims. Legacy rows are preserved; author foreign keys added to the existing schema use `NOT VALID` so historical bad rows do not block startup while new writes are checked.

## Redis guardrails and keys

| Key | Type | Purpose |
|---|---|---|
| `post:{id}:bot_count:v3` | String integer | Committed plus outstanding Redis reservations; initialized from the locked PostgreSQL count if missing. |
| `cooldown:bot_{bot}:user_{user}` | String with TTL | 10-minute bot-to-user cooldown; value is reservation UUID. |
| `bot:{id}:activity` | Sorted set with window TTL | UUID members scored by Redis time; sliding-window bot activity. |
| `bot:reservations:pending` | Sorted set | Encoded reservation IDs and identities, scored by recovery deadline. |
| `user:{id}:comment_cooldown` | String with TTL | Fast scheduler hint; PostgreSQL comment history is also checked. |
| `user:{id}:notif_cooldown` | String with TTL | Fast delivery throttle hint; PostgreSQL delivery history is also checked. |
| `notifications:pending` | List | Notification event IDs waiting to be claimed. |
| `notifications:processing`, `notifications:delayed` | Sorted sets | Visibility and retry deadlines. |
| `notifications:payload`, `notifications:attempts` | Hashes | Message payload and delivery failure counts. |
| `notifications:dedupe:{uuid}` | String with TTL | Idempotent outbox publication for 30 days. |
| `notifications:dead` | List | Failed events after the configured retry limit. |

The reservation Lua script uses `TIME`, `SETNX`, `GET`, `EXISTS`, `ZREMRANGEBYSCORE`, `ZCARD`, `INCR`, `SET PX`, `ZADD`, and `PEXPIRE` in one atomic Redis execution. It returns before writes when a limit fails. A unique UUID prevents equal timestamps from merging sorted-set entries. The sliding window removes expired scores on access and gives the set a window TTL. Work is approximately **O(log n + m)** for *n* active entries and *m* expired entries removed. Accepted requests cost one Redis script round trip after the database row lock. A recovery script uses `ZREM` as the idempotency gate before decrementing a failed reservation.

Recovery scans a bounded number of overdue reservation IDs. It locks the PostgreSQL quota row, checks for a committed `comments.reservation_id`, and either finalizes or compensates in Redis. The lock prevents recovery from releasing a request whose database transaction is still active. The comment transaction has a 30-second timeout; the default recovery grace is five minutes. Redis persistence uses append-only files in the updated Compose service. Pending reservation records remain until finalization or recovery so they are not silently expired; monitor backlog if recovery is unavailable.

## Outbox, retries, and notification guarantees

Comment and outbox inserts share one PostgreSQL transaction. The publisher claims up to 100 due rows using `FOR UPDATE SKIP LOCKED`, then releases that short transaction before calling Redis. Expired processing leases can be claimed again. The Redis enqueue Lua script inserts the stable event UUID only once while its dedupe marker exists. Publisher failures persist a reason and exponential backoff; exhausted events become `DEAD`. Published events are removed after a configurable retention period.

The notification worker claims IDs atomically into a visibility sorted set, groups a bounded batch by user, checks the 15-minute delivery cooldown, and logs one simulated notification or summary. Success records delivery time in PostgreSQL and acknowledges Redis entries. Failure or lease expiry schedules exponential retry; exhausted entries go to the Redis dead-letter list. New arrivals stay in pending while a batch is processed. A bounded `SCAN` migration moves entries from the previous `user:*:pending_notifs` lists into the new queue without `KEYS` or read-then-delete.

The outbox gives **atomic comment plus event persistence**. Publication and notification processing are **at least once**, with duplicate IDs suppressed during the dedupe TTL. A crash after simulated delivery but before acknowledgement may log the same notification again. Redis AOF improves durability but does not make Redis and PostgreSQL one transaction; an acknowledged Redis write lost during a Redis storage failure can still lose a published event. Virality scores and short-lived cooldown keys are projections and may lag or be absent after Redis failure. No external push delivery guarantee is claimed.

## Demo scheduler

Set `DEMO_ENABLED=true` to enable automated comments; it is off by default. Every three minutes, the worker acquires a Redis lease and renews it while scanning bounded keyset pages. A Redis cursor rotates the starting point, avoiding repeated preference for the oldest posts. Each candidate must have neither a notification delivered in 15 minutes nor any comment received in 30 minutes. Redis keys provide quick checks; PostgreSQL delivery/comment history covers Redis restarts. The worker calls the same comment service as HTTP requests, catches individual failures, and stops if it loses its lease. A long process pause can still permit overlapping in-flight calls; the database quota and Redis Lua checks remain authoritative.

Set `SEED_DEMO_DATA=true` to seed 50 bots, 20 users, and 60 posts. `SEED_DEMO_BOTS=true` seeds only the bots. Names and post content are stable, so repeated starts skip existing rows. A PostgreSQL advisory transaction lock coordinates concurrent seeders. Both switches default to false.

## API

| Method | Path | Result |
|---|---|---|
| `POST` | `/api/users` | `201` user |
| `POST` | `/api/bots` | `201` bot |
| `POST` | `/api/posts` | `200` post (legacy contract) |
| `POST` | `/api/posts/{postId}/comments` | `200` comment; `429` guardrail rejection |
| `POST` | `/api/posts/{postId}/like?userId={id}` | `201` like; `409` duplicate |

```bash
curl -s -X POST http://localhost:18081/api/users -H 'Content-Type: application/json' -d '{"username":"demo_alice","isPremium":false}'
# {"id":1,"username":"demo_alice","premium":false} (IDs depend on your database)
curl -s -X POST http://localhost:18081/api/posts -H 'Content-Type: application/json' -d '{"authorId":1,"content":"A post"}'
curl -s -X POST http://localhost:18081/api/bots -H 'Content-Type: application/json' -d '{"name":"helper_bot"}'
curl -i -X POST http://localhost:18081/api/posts/1/comments -H 'Content-Type: application/json' -d '{"authorId":2,"content":"Interesting perspective"}'
```

The comment response contains `authorId` and the historical `auhtorId` spelling for compatibility. `429` includes `Retry-After` for cooldown and sliding-window rejections; the lifetime post cap has no finite retry time. Validation failures return `400`, missing resources `404`, conflicts `409`, and unexpected failures a generic `500` without internal details. **The API currently trusts caller-supplied author IDs.** It is a demonstration system, not an authenticated public service; a real deployment must derive identity from authentication before accepting user or bot actions.

## Configuration and operations

| Variable/property | Default | Purpose |
|---|---|---|
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | Local PostgreSQL on `localhost:5433`, `postgres`/`postgres` | Database connection; supply real credentials externally outside local development. |
| `REDIS_HOST`, `REDIS_PORT`, `REDIS_DATABASE` | `localhost`, `6379`, `0` | Redis connection. |
| `DEMO_ENABLED`, `SEED_DEMO_DATA`, `SEED_DEMO_BOTS` | `false` | Demo traffic and fixtures. |
| `guardrails.bot.post-limit` | `100` | May be lowered; values above 100 are rejected at startup. |
| `guardrails.bot.cooldown-ms` | `600000` | Bot/user cooldown. |
| `guardrails.bot.activity-limit`, `activity-window-ms` | `30`, `3600000` | Sliding-window activity. |
| `guardrails.bot.recovery-grace-ms`, `recovery-delay-ms` | `300000`, `30000` | Abandoned reservation recovery. |
| `notifications.batch-size`, `batch-delay-ms` | `100`, `300000` | Notification batch. |
| `notifications.max-attempts`, `visibility-ms` | `5`, `60000` | Notification retry/lease. |
| `notifications.outbox-max-attempts`, `outbox-poll-ms` | `8`, `5000` | Outbox retry/claim. |
| `notifications.outbox-retention-days` | `7` | Published-event cleanup. |

Local IntelliJ: start the existing Docker services, then run `SocialGuardrailsApiApplication` with default local settings. Maven: `./mvnw spring-boot:run` (Windows: `mvnw.cmd spring-boot:run`). The database is never recreated; Flyway applies additive migrations.

```bash
docker compose up -d --build
docker compose ps
docker compose logs -f app
curl http://localhost:18081/actuator/health
docker compose stop app
docker compose down                 # keeps named volumes
```

The Compose file binds PostgreSQL to `127.0.0.1:5433`, Redis to `127.0.0.1:6379`, and the app to `127.0.0.1:18081`. It uses health checks, internal service hostnames, a persistent PostgreSQL volume, and an AOF-backed Redis volume. An existing Redis anonymous volume needs a deliberate migration: stop that Redis container, copy its `dump.rdb` into the named volume, start Redis once with AOF disabled so it loads the RDB, run `CONFIG SET appendonly yes` and wait for the AOF rewrite to complete, then restart the Compose Redis service. Verify key counts before and after; starting with AOF enabled immediately can load an empty AOF instead of the copied RDB. Keep the original volume as a fallback. The existing PostgreSQL volume is reused without deletion.

## Tests, load, and metrics

Create the isolated test database once: `docker exec social-postgres createdb -U postgres social_guardrails_test`. If it already exists, keep it. Run `./mvnw clean package`; integration tests use that database and Redis logical databases 12–15. They never flush Redis or delete the application database. The verified suite has 20 tests covering concurrent final-slot claims, cooldown/rate rejection, invalid authors, rollback/outbox atomicity, recovery and idempotent compensation, `SKIP LOCKED`, notification duplicates/retries/dead letters/lease expiry, scheduler eligibility, and seeding. An `EXPLAIN (ANALYZE, BUFFERS)` on the isolated database measured a 0.318 ms execution for the indexed legacy bot-count query over 100 matching comments; this tiny fixture is insufficient for a general query performance claim.

For a dedicated load run, start an app against `social_guardrails_test` with `REDIS_DATABASE=11`, then run:

```bash
python scripts/loadtest.py --base-url http://localhost:18080 --mode cap --requests 120 --workers 16
python scripts/loadtest.py --base-url http://localhost:18080 --mode cooldown --requests 40 --workers 16
python scripts/loadtest.py --base-url http://localhost:18080 --mode activity --requests 40 --workers 16
```

Each run creates uniquely named fixture records and reports HTTP status counts, throughput, and p50/p95/p99 latency. Fixture creation is excluded from the timing. These are **single-run local measurements**, not production capacity claims. The app ran in a Java 17 container against PostgreSQL 16 and Redis 7 on Docker Desktop for Windows. The host reported 12 logical processors and 16 GB RAM; Docker reported 12 CPUs and about 7.6 GiB available memory. Other local processes were running.

| Mode | Requests / workers | HTTP 200 / 429 | Comment phase | Throughput | Mean / p50 / p95 / p99 latency |
|---|---:|---:|---:|---:|---:|
| Post cap | 120 / 16 | 100 / 20 | 16.905 s | 7.10 req/s | 2118.0 / 2089.6 / 2331.2 / 2369.1 ms |
| Post cap | 120 / 32 | 100 / 20 | 8.542 s | 14.05 req/s | 2122.9 / 2110.4 / 2250.7 / 2280.3 ms |
| Bot/user cooldown | 40 / 16 | 1 / 39 | 6.273 s | 6.38 req/s | 2087.8 / 2088.0 / 2111.9 / 2112.2 ms |
| Bot activity window | 40 / 16 | 30 / 10 | 6.248 s | 6.40 req/s | 2084.0 / 2083.5 / 2102.9 / 2104.4 ms |

The repeated ~2-second latency deserves profiling before any throughput claim; these numbers mainly demonstrate that the limits remained correct at the measured concurrency. The measurements preceded a small optimization that removed an extra quota-row query on the common write path, so they should not be treated as current throughput estimates. The load script reports each run's random fixture ID for repeatable database inspection.

`/actuator/health` exposes PostgreSQL and Redis health. `/actuator/prometheus` exposes low-cardinality counters/gauges for bot reservations and rejections, compensation/recovery, outbox backlog/failures, notification delivery/retry/dead letters, and scheduler execution. Do not expose Actuator publicly without access controls. Watch outbox and Redis dead-letter sizes, pending reservations, and the processing lease backlog.

## Limits and next steps

The simulated notification sink is a logger. An external provider should accept stable event IDs, set request timeouts, and deduplicate on those IDs. Redis loss after outbox publication remains a durability gap; for stronger guarantees, retain outbox events until downstream acknowledgement or use a provider-side durable queue. Existing Redis activity counts and short cooldowns may be lost if the old container is recreated without migrating its data, though PostgreSQL still enforces the 100-comment cap. The API needs authentication and authorization before public deployment. A dedicated load environment and more data are required for meaningful scalability conclusions.

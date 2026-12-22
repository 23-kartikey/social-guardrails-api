# Social Guardrails API: technical study guide

This guide describes the implemented code, including its limits. Read [README.md](README.md) first for setup and API usage. The notification sink currently logs a simulated delivery; it does not call a push provider.

## Explain the project

**30 seconds.** “I built a Spring Boot social-feed API that permits synthetic bot comments while enforcing a 100-comment lifetime post cap, a bot-to-user cooldown, and a sliding-window activity rate. Redis Lua handles fast atomic reservations. PostgreSQL holds the durable comment and quota, a transactional outbox prevents a committed comment from losing its notification event, and background workers recover crashes and process notifications at least once.”

**Two minutes.** Start with the race: separate Redis `GET`/`INCR` checks allowed competing calls to pass or consume quota on rejection. Now a Lua script evaluates all three limits and reserves atomically. The writer locks a PostgreSQL quota row before the Redis call, so a Redis restart cannot reset the lifetime cap or let two transactions both commit the 100th slot. Comment plus outbox event commit together. A publisher claims due outbox rows with `FOR UPDATE SKIP LOCKED` and queues stable event UUIDs in Redis using an idempotent Lua script. A worker claims notification IDs with visibility deadlines and retries or dead-letters failures. Demo bot traffic is opt-in, bounded, and coordinated by a renewable lease. PostgreSQL is the durable source of truth for comments, quota, events, and delivery history; Redis stores fast guards and work queues.

**Five minutes.** Trace `PostController.createComment` → `CommentService.createComment` → `CommentWriter.write`. Explain author/parent validation, `post_bot_quota FOR UPDATE`, the Redis Lua reservation, `comments.reservation_id`, and outbox save in one PostgreSQL transaction. Discuss the outer catch that compensates a failed database commit and the recovery worker that examines overdue reservation UUIDs under the same PostgreSQL row lock. Then trace `OutboxPublisher.publish`: a short claim transaction uses `SKIP LOCKED`; Redis enqueue deduplicates by the outbox UUID; a successful publish marks the row `PUBLISHED`, while failures persist attempts, exponential backoff, and a reason. Finally trace `NotificationScheduler`: a Lua claim establishes a visibility deadline; messages are grouped by user; the current sink logs a simulated summary; PostgreSQL records delivery time; Lua acknowledges, delays, retries, or dead-letters. Finish with failure windows: Redis and PostgreSQL are not one transaction, logging is not external delivery, and Redis storage loss after publication can lose queued work.

**Problem being solved.** Bot activity can overwhelm posts and users under concurrency. Notifications can be lost by read-then-delete batching or by crashing between a committed comment and queue publication. A scheduler can overload memory, starve later posts, or overlap across instances. The design enforces a hard durable lifetime cap, fast atomic short-term limits, bounded background work, and observable retries while retaining existing REST endpoints.

**Recommended source reading order.** `PostController` and `CommentRequest`; `CommentService`; `CommentWriter`; `PostBotQuotaService`; `BotGuardrailService`; Flyway V1–V4; `ReservationRecovery`; `NotificationOutboxEvent` and `OutboxStore`; `OutboxPublisher`; `NotificationService`; `NotificationScheduler`; `BotCommentScheduler`; `DataSeeder`; integration tests. Keep the README diagrams nearby.

## Full request lifecycle

1. Spring MVC validates JSON fields. The comment service resolves the post, validates that the author is a real user or bot, checks the parent belongs to the post, and enforces depth 20.
2. For a bot, the writer begins a PostgreSQL transaction and locks or creates `post_bot_quota` for the post. A committed count of 100 rejects immediately.
3. Under that lock, one Redis Lua script initializes a missing counter from the committed count, prunes the bot activity sorted set, evaluates post/cooldown/window limits, and reserves using a UUID. A rejection changes no quota or cooldown.
4. The same PostgreSQL transaction inserts the comment with `reservation_id`, increments the durable quota, and inserts an outbox event with a stable UUID. Commit makes all three durable together.
5. After commit, the service removes the pending Redis reservation. If commit failed, the outer service compensates the reservation. If the process died, recovery checks the database receipt under the quota row lock before doing either action.
6. The outbox publisher claims due events in a short PostgreSQL transaction, publishes the UUID to the Redis queue idempotently, and records success or a retry/dead-letter state.
7. The notification worker claims a bounded batch into a visibility sorted set, respects the 15-minute delivery history, logs a simulated notification or summary, records delivery history, and acknowledges. Failure leads to delayed retry or dead letter.

## Feature implementation playbooks

### 1. Atomic bot guardrails

**Original problem and weakness:** Independent counter increment and cooldown `SET` could overcount on rejection and leave a cooldown after another check failed. A single-instance Java lock would not protect other application instances.

**Current implementation:** `BotGuardrailService.reserve` executes Lua with a post integer, bot/user TTL key, activity sorted set, and pending reservation sorted set. Redis executes the script as a critical section. It uses server `TIME` and unique UUID members. The script checks all limits before `INCR`, `SET PX`, or `ZADD`; compensation uses `ZREM` of the pending reservation as an idempotency gate. `BotCommentLimitException` carries a reason and retry time. Expected Redis work is O(log n + m), where *m* expired activity entries are pruned; active set memory is bounded by the activity limit and window TTL.

**Build it yourself:** Define stable key names; write a Lua script that reads all constraints, returns reason codes before writes, then applies all reservation writes; test concurrency with more calls than slots; add an idempotent release script. A Redis transaction with client-side reads is insufficient because the decision occurs outside the atomic section. `WATCH`/`MULTI` can work but needs conflict retries and more round trips. Redis is an optimization for short-term limits, not the sole durable authority for the lifetime cap.

**Failure/trade-off:** Redis unavailability fails the bot request closed. A stranded reservation is conservative until recovery. Temporary pending records are retained for correctness rather than silently TTL-deleted. Activity and cooldown data can be lost if Redis persistence is lost; PostgreSQL still protects the 100-comment cap.

### 2. Durable quota and reservation recovery

**Original weakness:** Redis counter initialization from an unlocked database count can race a concurrent commit; a process death after reservation strands a slot. A blind cleanup could release another request's valid slot.

**Current implementation:** `PostBotQuotaService.lockAndCount` creates and locks a row with `SELECT ... FOR UPDATE`. `CommentWriter.write` holds that lock through reservation and commit. `comments.reservation_id` is a unique durable receipt. `ReservationRecovery` scans overdue Redis reservation members; a `TransactionTemplate` locks the same quota row, checks the receipt, and finalizes or compensates. PostgreSQL's row lock excludes a live transaction for the same post. Recovery and compensation are idempotent because both first remove the exact pending member. The database count remains at most 100.

**Build it yourself:** Migrate a quota table, backfill legacy comments, acquire its lock before reading the count and touching Redis, write a unique reservation UUID onto the comment, then implement a scanner that checks the receipt under the same lock. A fixed Redis TTL without database coordination is unsafe: it can expire while a valid transaction is still committing. A purely PostgreSQL rate limiter would avoid cross-store work but lose the low-latency expiring-key and sorted-window operations already used here.

**Failure/trade-off:** Bot writes to the same post serialize on one PostgreSQL row; this is deliberate because the cap is small and strict. Recovery waits behind an active transaction; the writer has a 30-second timeout and recovery a five-minute grace. A Redis outage during compensation leaves a conservative overcount until a later sweep. A Redis storage loss rebuilds the counter from committed PostgreSQL data.

### 3. Transactional outbox

**Original weakness:** Saving a comment and then calling Redis allowed a process crash between those steps to leave no notification event. Calling Redis before commit could publish an event for a rolled-back comment.

**Current implementation:** `CommentWriter.write` inserts `NotificationOutboxEvent` in the same database transaction as the comment and quota update. `OutboxStore.claim` atomically updates bounded due rows using `FOR UPDATE SKIP LOCKED`, a lease token, and deadline. `OutboxPublisher` publishes outside the claim transaction; a stable UUID lets Redis reject duplicate enqueue attempts. The store records attempts, next attempt, error text, `PUBLISHED`, or `DEAD`. Exponential backoff is capped; a periodic cleanup removes old published rows. A `SKIP LOCKED` claim scans the indexed ready set and locks at most the batch size.

**Build it yourself:** Add an outbox table; insert event and domain row in one transaction; write a short claim transaction; publish outside it; update outcome only if your lease token still owns the row. Publish before marking success so crashes cause retry rather than silent omission. Direct `@Async` callbacks and in-memory queues cannot survive process death. Two-phase commit would increase operational complexity and still need careful failure handling.

**Failure/trade-off:** Publication is at least once. A crash after Redis accepts the event but before marking `PUBLISHED` causes a retry; Redis dedupes while its marker survives. A database outage after claim leaves the lease to expire. A permanently failing event is retained as `DEAD` with its reason for inspection.

### 4. Notification batching

**Original weakness:** `KEYS` blocks Redis at scale, and reading a list then deleting it can erase new arrivals. `RPOPLPUSH` is deprecated and did not provide a bounded retry count or visibility deadline.

**Current implementation:** `NotificationService.enqueue` uses Lua to atomically create a dedupe marker, payload hash entry, and pending-list entry. `NotificationScheduler` uses Lua `RPOP` + `ZADD` to claim an ID with a visibility deadline. It groups a bounded batch by user, checks Redis and PostgreSQL delivery history, and logs a simulated summary. ACK removes the processing member and payload. Failure/lease expiry increments an attempt count, schedules exponential delay, or moves the payload to `notifications:dead`. `LegacyNotificationMigration` uses bounded `SCAN` plus atomic `RPOP` and enqueue for old per-user lists. Queue claim is O(1) for list pop plus O(log n) for visibility insert; recovery scans bounded due sorted-set members.

**Build it yourself:** Store stable IDs separately from payloads; claim atomically; make the claim visible to recovery; ACK only after delivery; cap retries and keep dead-letter evidence. Add a dedupe key for outbox replay. Redis Streams with consumer groups and `XAUTOCLAIM` is a valid alternative, but this project's list/zset model keeps explicit delayed retry and dead-letter behavior understandable without extra infrastructure.

**Failure/trade-off:** A crash after the log call but before ACK can log a duplicate. A real provider should accept the event UUID to dedupe externally. The Redis queue is not a PostgreSQL transaction; AOF improves durability but does not eliminate acknowledged-write loss from a severe Redis storage failure. Dead letters need operational review.

### 5. Scheduled demo comments

**Original weakness:** The scheduler loaded all posts, always favored early records, and could overlap across app instances. It checked only volatile Redis keys.

**Current implementation:** `BotCommentScheduler` exists only with `DEMO_ENABLED=true`. It scans configurable keyset pages using the last inspected ID as a Redis cursor, loads at most 50 bots, attempts a bounded number of comments, and uses the normal comment service. Redis and PostgreSQL both contribute to the 15-minute notification and 30-minute comment eligibility checks. A token-owned Redis lease is renewed by a daemon heartbeat; the loop stops if ownership is lost. Each candidate failure is logged and counted without ending the batch. A page query costs O(log P + page size) with an ID index, versus unbounded table loading.

**Build it yourself:** Gate the bean by configuration, page by primary key, persist a cursor, acquire and renew a token lease, check eligibility, then call the existing service. An offset page becomes slower for deep tables and can repeatedly favor early posts. A process-local `synchronized` block cannot coordinate replicas. Lease expiry during a long in-flight call can still cause overlap; downstream guardrails remain authoritative.

### 6. Idempotent demo seeding

**Original weakness:** Seeding happened on ordinary startup and skipped all bot creation if any bot existed; two instances could race name checks.

**Current implementation:** `DataSeeder` runs only when demo seed flags are set. It takes a PostgreSQL advisory transaction lock, then checks stable bot names, user names, and post content before inserting 50 bots, 20 users, and 60 posts. The user name uniqueness constraint adds a database safeguard. Work is O(50 + 20 + 60) lookups/inserts on startup.

**Build it yourself:** Choose stable fixture identifiers, guard the whole operation with one database lock, perform existence checks, and test repeated and concurrent runs. A process-local lock is insufficient for two instances; a table-wide lock would be heavier than the advisory lock here. The demo data is deliberately simple and should not be treated as representative production traffic.

### 7. Schema, API, and observability

Flyway V1 builds a fresh schema; an existing database is baselined at V1 and receives additive V2–V4 changes. `ddl-auto=validate` catches mapping drift. Indexes support post/comment lookups and outbox claims. Request DTOs validate required content and positive IDs; `GlobalExceptionHandler` maps expected failures to 400/404/409/429 and hides internal 500 details. Micrometer records low-cardinality counters, gauges, and scheduler duration; Actuator exposes health and Prometheus metrics. These choices prioritize demonstrable correctness without adding unrelated services.

## Computer science connections

**Directly implemented Java concepts.** Constructor dependency injection creates service boundaries that can be mocked in tests. An interface (`JpaRepository`) separates repository usage from implementation. Exceptions carry HTTP-relevant failure categories. Immutable records hold reservation and claimed-event identities. `AtomicReference` passes a reservation ID across a Spring transaction proxy so the caller can compensate even when commit fails. `ExecutorService` drives concurrent integration tests; the scheduler heartbeat uses one daemon `ScheduledExecutorService` and shuts it down at bean destruction. Java memory visibility within one process is not enough for distributed correctness: Redis scripts and PostgreSQL locks are the cross-process atomic mechanisms.

**Directly implemented operating-system concepts.** HTTP requests run on server threads; the scheduler runs on background threads. Competing threads create race conditions around final slots, so the quota row and Lua script act as critical sections with mutual exclusion. A process crash releases PostgreSQL transaction locks but leaves Redis state requiring recovery. A blocking database row lock may wait and consume a connection/thread; the writer transaction timeout limits that wait. Context switching and heap memory management are related theory, not directly controlled by this application. The design avoids loading every post into memory.

**Directly implemented networking concepts.** HTTP/JSON requests reach controllers over TCP. The app uses separate pooled PostgreSQL connections (Hikari) and Redis connections. Each round trip adds latency; one Lua reservation avoids several Redis calls, while the durable quota adds a database lock round trip. Connection timeouts and provider-side timeouts matter when integrating a real push service; the present log sink has no network call. Retrying after a timeout is ambiguous because the remote side may have processed the request, which is why stable event IDs and idempotency matter.

**Directly implemented DBMS concepts.** The comment/outbox/quota transaction is atomic, consistent, isolated by PostgreSQL row locking, and durable after commit (ACID). PostgreSQL's default `READ COMMITTED` plus `FOR UPDATE` serializes writes for one post; a general `COUNT(*)` read without a lock would allow a write-skew race. MVCC lets ordinary readers proceed while one quota row is locked. Primary/foreign keys and unique constraints protect relationships and duplicate reservation IDs. Flyway manages versioned changes; indexes reduce scan work but add write cost. `EXPLAIN ANALYZE` should be used on real datasets rather than guessed from query syntax.

**Directly implemented distributed-systems concepts.** Redis Lua is atomic within one Redis instance; it is not atomic with PostgreSQL. The post quota is the durable authority. Compensation and recovery reconcile the two systems. Token-owned leases coordinate the scheduler and workers; an expired lease may allow duplicate work. Stable event IDs, dedupe markers, and lease-token updates support at-least-once publication. Outbox and Redis queues provide eventual processing, not exactly-once external delivery. Bounded batches provide backpressure; dead letters preserve failed work for investigation. Horizontal scaling works for independent posts and outbox rows but a hot post serializes on its quota row.

**Directly implemented data structures and algorithms.** Redis strings serve as counters and TTL flags, hashes hold notification payloads/attempts, lists provide FIFO-style pending work, and sorted sets order sliding-window activity and visibility/retry deadlines. Keyset pagination tracks the last ID instead of scanning increasing offsets. `LinkedHashMap` groups a batch by user in insertion order. Hash-map lookup is expected O(1), sorted-set operations O(log n), and a batch uses O(batch size) JVM memory. Java's `synchronized` and explicit thread locks are related theory but do not provide cross-instance safety here.

## Interview questions and answers

### Basic project questions

1. **What are the three bot limits?** The post has at most 100 committed bot comments, one bot must wait 10 minutes before commenting to the same user again, and each bot has a configurable sorted-set activity window (default 30 per hour). The PostgreSQL quota is authoritative for the lifetime cap; Redis enforces the fast checks.
2. **Why is this more than CRUD?** The interesting work is coordinating concurrent writes and crash recovery across PostgreSQL and Redis. The API also has bounded scheduled jobs, an outbox, retries, dead letters, migrations, metrics, and integration tests.
3. **What is the source of truth?** PostgreSQL owns committed comments, the durable per-post quota, outbox events, and recorded notification delivery time. Redis owns transient cooldown/activity state and queue processing state.
4. **What is the notification product today?** It logs a simulated notification or summary. The architecture is prepared for a real provider but does not claim that a phone received a push message.
5. **Which API contract did you preserve?** The original POST endpoints remain; creating a post still returns its legacy `200`. The comment response includes both corrected `authorId` and historical `auhtorId` fields to avoid breaking old readers.
6. **What is disabled by default?** Automated bot comments and synthetic seed data. Demo behavior requires explicit flags, so ordinary startup does not generate traffic or records.

### Java and Spring Boot questions

7. **Why split `CommentService` from `CommentWriter`?** The writer is a separate Spring bean with a transaction proxy. The outer service can observe a commit-time exception and compensate Redis; self-invoking an `@Transactional` method would bypass the proxy.
8. **Why does the writer accept an `AtomicReference`?** The reservation UUID is created inside the proxied transaction. If commit throws before returning, the outer caller still needs that UUID; the holder carries it out. It is not used to make Redis or PostgreSQL operations atomic.
9. **Why use constructor injection?** Required dependencies are explicit, immutable after construction, and easy to replace in tests. It also avoids partly initialized service objects.
10. **Where is exception translation performed?** `GlobalExceptionHandler` maps known domain/validation errors to 400, 404, 409, or 429. Unexpected runtime failures are logged server-side and returned as a generic 500 to avoid exposing internals.
11. **Why use immutable records for reservations?** A reservation's UUID and identities must not change after creation. Record equality and accessors make passing that value through recovery and tests straightforward.
12. **How is the heartbeat thread cleaned up?** `BotCommentScheduler` owns one daemon scheduled executor and shuts it down through `@PreDestroy`. Each run cancels its lease-renewal task in `finally`.

### Redis questions

13. **Why Lua instead of separate Redis commands?** A separate check and increment can interleave with another request. A Lua script executes as one Redis operation and returns a rejection before any reservation writes.
14. **Why use Redis `TIME`?** It gives all instances one clock for sorted-set scores and expiry decisions. Application clocks may differ enough to skew a sliding window.
15. **Why are sorted-set members UUIDs?** Scores are timestamps and can collide. A timestamp used as the member would overwrite another request; UUIDs keep every accepted request distinct.
16. **How are expired rate entries removed?** The reservation script calls `ZREMRANGEBYSCORE` before `ZCARD`, then refreshes a window TTL. The active sorted set cannot grow beyond the configured limit under normal operation.
17. **Why is the post counter key versioned `v3`?** Earlier code used unsafe counter semantics. A new key lets the script initialize from the durable PostgreSQL count without trusting potentially inflated legacy Redis values.
18. **Why does the pending reservation sorted set have no TTL?** The member is evidence needed for safe compensation after a crash. Silently expiring it could strand a count without enough information to repair it; recovery and backlog monitoring provide cleanup.

### Concurrency questions

19. **How do 10 calls competing for one remaining slot behave?** PostgreSQL locks one `post_bot_quota` row. The first transaction commits the 100th comment; later transactions see count 100 and reject. The real integration test asserts exactly one commit.
20. **Does a Java `synchronized` method solve this?** No. It protects only threads in one JVM. Two application containers need Redis atomic scripts and PostgreSQL row locks.
21. **What if the Redis scheduler lease expires?** Another instance can obtain it. The original worker checks renewal success and stops before the next candidate; an already in-flight call may overlap, but normal comment guardrails still decide acceptance.
22. **Why use `FOR UPDATE SKIP LOCKED` for the outbox?** Multiple workers can claim different due rows without waiting on each other's row locks. Claim transactions stay short, and lease tokens prevent stale workers from overwriting later outcomes.
23. **Where could a race remain in notification delivery?** A worker may log a delivery then crash before recording history and ACK. A later worker retries the same event. This is at-least-once behavior, not exactly once.
24. **How do you test races reliably?** Use real Redis/PostgreSQL, a dedicated test database, unique fixture IDs, thread pools and barriers or row locks, then assert durable final state. Unit mocks alone cannot prove atomicity.

### DBMS questions

25. **Why is `READ COMMITTED` sufficient for the post cap?** The code locks the quota row before reading and updating it; competing transactions serialize at that row. Without the lock, two `COUNT(*)` reads could both see 99 and both insert.
26. **Why maintain a quota row instead of counting comments every time?** A row gives a cheap durable value and a lock target. Counting a large comments table on each request adds work and still requires a lock to avoid write skew.
27. **How is legacy quota data preserved?** Flyway V2 backfills `post_bot_quota` from existing bot comments. A post without a row gets one initialized from existing comments when first used.
28. **Why store `reservation_id` on comments?** It is a unique durable receipt. Recovery can distinguish a committed reservation from an abandoned one even when the original process has died.
29. **What does the outbox transaction guarantee?** Comment, quota increment and notification event either all commit or all roll back. It does not guarantee that Redis or an external provider has received the event.
30. **Why add indexes?** The post/author and created-time indexes support bounded history checks, while `(status,next_attempt_at,id)` supports due outbox claims. Indexes consume storage and add write cost, so they are tied to actual queries.

### Operating system questions

31. **What happens to a PostgreSQL row lock on process death?** Its connection closes and PostgreSQL rolls back the transaction, releasing the lock. Redis reservation state survives separately and must be recovered.
32. **What is a critical section in this project?** The Lua reservation decision is one Redis critical section; the quota row lock protects the per-post database critical section. Both prevent concurrent state transitions from observing stale values.
33. **Where are blocking operations?** JDBC row-lock waits, network calls to PostgreSQL/Redis, and a real future push provider would block worker threads. The comment transaction has a 30-second timeout and the workers use bounded batches.
34. **Does the daemon heartbeat make correctness depend on JVM thread scheduling?** Lease renewal can be delayed by process pauses. The scheduler checks whether it lost the token and stops; database and Redis guardrails protect comment limits even if overlap happens.
35. **How is memory bounded during a sweep?** It loads a fixed page of posts, at most 50 bots, and a fixed notification or outbox batch. It does not retain the entire posts table in the heap.
36. **Could deadlock occur on quota rows?** Each bot comment locks only one post quota row, so this path has no cycle across multiple quota rows. Other transactions should keep a consistent lock order if expanded later.

### Networking questions

37. **Why does one Lua call help latency?** It replaces multiple client/server round trips for checking and updating Redis limits. Each network hop adds overhead and allows interleaving if the decision is made client-side.
38. **Why is a timeout ambiguous for event publication?** Redis may have applied the write before the client timed out. Retrying with the same event UUID is safe because the enqueue Lua script deduplicates it.
39. **What connections are pooled?** Hikari manages PostgreSQL JDBC connections; Spring Data Redis's client manages Redis connections. Holding a DB transaction while waiting on Redis consumes one pooled DB connection, a deliberate trade-off for the strict post cap.
40. **Why does Docker use `postgres` and `redis` hostnames?** Compose puts services on an internal network with DNS names. `localhost` inside the app container refers to that container, not the database container.
41. **What does HTTP 429 tell the caller?** The guardrail denied the request. Cooldown/window denials include `Retry-After` as a conservative wait; a lifetime post cap has no finite retry time.
42. **What would change for a real push provider?** Add a client with connection/read timeouts, stable event IDs in provider requests, idempotent provider handling if offered, and explicit response/error classification. The current sink only writes a log line.

### Distributed system design questions

43. **Why not claim exactly-once delivery?** Database commit, Redis enqueue, log output, delivery-history write and Redis ACK are separate operations. A crash between any two can cause retry or loss from storage failure; stable IDs reduce duplicates but do not create one atomic transaction.
44. **What consistency model does the user see?** The comment is durable when HTTP success returns. Its notification is processed eventually; short Redis projections such as virality may lag after an outage.
45. **Why use a transactional outbox?** The event is committed with the domain write, so a crash immediately after commit does not erase the intent to notify. The publisher can resume later.
46. **What makes compensation idempotent?** The Lua release removes the exact pending reservation member first. Only the worker that removes it decrements the counter; repeated calls return without changing quota.
47. **What makes outbox updates safe after lease expiry?** `published` and `failed` update only when the event still has the worker's `lock_token` and `PROCESSING` status. A stale worker cannot overwrite a newer claim.
48. **How does the design scale horizontally?** Outbox workers take distinct rows using `SKIP LOCKED`, Redis Lua decisions are global, and bot schedulers use a token lease. A single hot post remains serialized by its quota row, which is appropriate for a strict 100-item cap.

### Failure scenario questions

49. **PostgreSQL fails after Redis reserves; what happens?** The outer comment service catches the transaction failure and runs idempotent Redis compensation. If Redis also fails, the pending member remains for a later recovery sweep.
50. **The process dies after reservation but before database commit; what happens?** PostgreSQL rolls back and releases the quota lock. After the grace period, recovery locks the row, finds no `reservation_id` receipt, and compensates Redis.
51. **The process dies just after commit but before Redis finalization; what happens?** Recovery finds the committed reservation UUID on a comment and removes only the pending marker. The durable quota and outbox are already committed.
52. **Redis restarts and the post counter is missing; what happens?** A new bot transaction locks the PostgreSQL quota row and supplies the committed count to Lua `SETNX`. The database cap also independently rejects the 101st comment.
53. **The outbox publisher dies after Redis accepts the event; what happens?** Its database lease expires and the event is retried. Redis's stable-UUID dedupe marker prevents another queue entry while the marker survives.
54. **The notification worker dies after claim; what happens?** The processing sorted-set deadline expires. A later sweep increments the attempt count and schedules retry or moves the entry to the dead-letter list.

### Scalability questions

55. **What is the largest scheduler scan per run?** `demo.scan-pages` times `demo.scan-page-size`, default five pages of 100 posts, with at most `demo.batch-size` successful comments. The keyset cursor rotates across runs.
56. **Where is a hotspot likely?** Many bots commenting on the same post contend for its PostgreSQL quota row. A queue per post might smooth bursts, but it would add latency and infrastructure for a cap of only 100.
57. **What metrics would reveal backlog?** `outbox.backlog`, `outbox.dead`, `notification.pending`, and `notification.dead` gauges, plus failure and retry counters. A growing backlog with flat published/delivered counters indicates a stuck downstream path.
58. **How could outbox throughput increase?** Run more app instances and tune the bounded claim size. `SKIP LOCKED` spreads different rows; database connection pool size, Redis throughput and notification provider capacity still bound useful concurrency.
59. **Why use keyset pagination?** `WHERE id > cursor ORDER BY id LIMIT n` uses the primary-key index and avoids deep `OFFSET` scans. It also gives a stable progression when new posts arrive.
60. **What is backpressure here?** The publisher and workers claim fixed-size batches and leave the rest durable for later polls. A slow sink increases backlog instead of causing unbounded application heap growth.

### Advanced follow-up questions

61. **Can Redis AOF alone guarantee no lost notification?** No. Acknowledged writes can be lost during severe Redis storage or replication failure, and the outbox is marked published after a Redis ACK. Stronger delivery requires retaining the outbox until durable downstream acknowledgement or a more durable broker/provider protocol.
62. **Can recovery release a valid in-flight reservation?** The normal writer and recovery both acquire the same PostgreSQL quota row lock. Recovery cannot inspect a live transaction's uncommitted comment until that transaction ends, so it either sees a committed receipt or a rollback. A direct caller bypassing the writer would not have this protection and is outside the supported write path.
63. **What if the Redis pending index is lost but the counter remains?** That violates the expected Redis persistence/atomic-key-state assumptions and may leave a conservative overcount. An operational reconciliation job could reset counters from PostgreSQL under quota locks after proving no active reservations, but this project does not automatically assume it is safe.
64. **Why is the dead-letter queue not an automatic infinite retry loop?** Repeated permanent failures can waste resources and hide an invalid payload or provider contract. Bounded attempts preserve the event and reason for diagnosis and controlled redrive.
65. **Would SERIALIZABLE isolation remove the need for the quota row?** It could abort one of two conflicting transactions, but the application would need robust transaction retries and still coordinate Redis reservations. An explicit row lock makes the per-post invariant and contention behavior easier to reason about.
66. **What would you change before public deployment?** Authenticate callers and derive author identity from credentials, use secrets rather than local defaults, secure Actuator, add a real idempotent delivery provider, test failover under separate hosts, and monitor/reconcile Redis storage failures. None of these should be claimed as already implemented.

## Live interview demonstration (PowerShell)

Use the dedicated test database, not your ordinary application data. The commands assume Docker Desktop, Java 17 or newer, Maven wrapper, Python 3, and the existing Compose PostgreSQL/Redis services. Do not run `docker compose down -v`.

```powershell
docker compose up -d postgres redis
docker exec social-postgres psql -U postgres -d postgres -tAc "SELECT 1 FROM pg_database WHERE datname='social_guardrails_test'"
# If the query returns nothing, run once:
docker exec social-postgres createdb -U postgres social_guardrails_test
./mvnw.cmd clean package
$env:DB_URL='jdbc:postgresql://localhost:5433/social_guardrails_test'
$env:REDIS_DATABASE='11'
$env:DEMO_ENABLED='true'
$env:SEED_DEMO_DATA='true'
java -jar target/social-guardrails-api-0.0.1-SNAPSHOT.jar --server.port=18080 --demo.bot-comment-delay-ms=10000 --notifications.batch-delay-ms=10000 --notifications.outbox-poll-ms=1000
```

Leave that process running in one terminal. In a second terminal, confirm health and create fresh records:

```powershell
$base='http://localhost:18080'
(Invoke-RestMethod "$base/actuator/health").status  # UP
$run=[guid]::NewGuid().ToString('N').Substring(0,10)
$user=Invoke-RestMethod "$base/api/users" -Method Post -ContentType 'application/json' -Body (@{username="demo_$run";isPremium=$false}|ConvertTo-Json)
$post=Invoke-RestMethod "$base/api/posts" -Method Post -ContentType 'application/json' -Body (@{authorId=$user.id;content='Interview post'}|ConvertTo-Json)
$bot=Invoke-RestMethod "$base/api/bots" -Method Post -ContentType 'application/json' -Body (@{name="bot_$run"}|ConvertTo-Json)
$body=@{authorId=$bot.id;content='First reply'}|ConvertTo-Json
(Invoke-WebRequest "$base/api/posts/$($post.id)/comments" -Method Post -ContentType 'application/json' -Body $body -SkipHttpErrorCheck).StatusCode  # 200
(Invoke-WebRequest "$base/api/posts/$($post.id)/comments" -Method Post -ContentType 'application/json' -Body $body -SkipHttpErrorCheck).StatusCode  # 429 cooldown
```

Inspect the real state. The outbox row may already be `PUBLISHED` because the demonstration publisher polls every second. The notification log is a simulation.

```powershell
docker exec social-redis redis-cli -n 11 GET "post:$($post.id):bot_count:v3"  # 1
docker exec social-redis redis-cli -n 11 ZRANGE "bot:$($bot.id):activity" 0 -1 WITHSCORES
docker exec social-postgres psql -U postgres -d social_guardrails_test -c "SELECT id,reservation_id FROM comments WHERE post_id=$($post.id)"
docker exec social-postgres psql -U postgres -d social_guardrails_test -c "SELECT status,attempts,last_error FROM notification_outbox ORDER BY created_at DESC LIMIT 5"
Invoke-WebRequest "$base/actuator/prometheus" | Select-Object -ExpandProperty Content | Select-String 'guardrail_bot|outbox|notification'
```

Run separate datasets for the lifetime cap, cooldown, and sliding window. The script prints status counts, throughput and latency from the actual run; it does not hardcode benchmark numbers. With an idle demo database and default limits, expect approximately 100 successes and 20 rejections for `cap`, one success and the rest cooldown rejections for `cooldown`, and 30 successes and 10 rate rejections for `activity`. Database or Redis state from earlier runs may affect the activity mode if the same bot is reused; the script creates unique bots and users on every run.

```powershell
python scripts/loadtest.py --base-url http://localhost:18080 --mode cap --requests 120 --workers 16
python scripts/loadtest.py --base-url http://localhost:18080 --mode cooldown --requests 40 --workers 16
python scripts/loadtest.py --base-url http://localhost:18080 --mode activity --requests 40 --workers 16
```

Inspect the simulated notification summary in the application logs after the configured 10-second sweep. To show the opt-in scheduler, leave the demo app running; the seeded posts are scanned in bounded keyset pages and eligible users may receive a synthetic comment. Some may be skipped because a recent notification/comment or a bot guardrail blocks them. Finally run the relevant tests in another terminal:

```powershell
./mvnw.cmd '-Dtest=BotGuardrailIntegrationTests,PersistenceIntegrationTests,NotificationBatchIntegrationTests,DataSeederIntegrationTests' test
```

Stop the Java process with Ctrl+C. The PostgreSQL and Redis volumes and the test records remain intact for inspection.

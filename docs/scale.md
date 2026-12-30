# Scaling Hirely — an audit-first learning plan

Goal: use Hirely as a practice ground for backend scaling. The rule for the whole plan is
**measure → find the bottleneck → fix one thing → measure again**. Do not add Kafka, Redis or
Kubernetes because they are on a list. Add each one because a number in your experiment log
shows you why you need it.

How to use this file:

1. **Phase 0** is an audit of the current code. It lists problems that exist today. Several of
   them (security, correctness) are not scale problems, so fix them first.
2. **Phase 1** builds the measurement setup: realistic data, a load test and metrics.
3. **Phases 2–7** are the scaling stages. Each says what problem it fixes, what to build, how to
   prove it worked, and what to study.

Status labels used below:

- **Confirmed**: visible directly in the code. I read it but did not execute it.
- **Verify**: very likely, but prove it with a query, log or test before you fix it.

---

## Phase 0 — Audit: what is wrong today

### 0.1 Security and hygiene (fix before anything else)

| ID | Finding | Evidence | Status |
|----|---------|----------|--------|
| S1 | **Secrets were committed to git.** `application.yaml` held the Gmail SMTP password, the DB password and the JWT signing secret. | `application.yaml`, `application.local.yaml` | **Fixed in code** on `fix/security-hygiene`: values moved to the gitignored `application.local.yaml` (loaded via `spring.config.import`; template in `application.local.example.yaml`); the tracked file holds `${ENV_VAR}` placeholders. **Still open and yours to do:** the old values remain in git history and must be treated as leaked, so rotate the SMTP password, DB password and JWT secret; rewriting history (`git filter-repo`) is optional and destructive on a shared remote. |
| S2 | **Data files were committed**: `hirely.db` (twice) and 5 resume PDF/DOCX files under `uploads/`. Resumes are personal data. | `git ls-files` | **Fixed in code**: untracked (`git rm --cached`; files stay on disk) and `*.db` / `uploads/` added to `.gitignore`. They remain in history. |
| S3 | **Any logged-in user can delete any job posting.** `DELETE /api/post-job/{id}` takes no user and has no ownership check. `SecurityConfig` only whitelists GET for `/api/post-job/*`, so DELETE falls through to `anyRequest().authenticated()`. A candidate can delete a company's job, and the cascade removes all its applications. | `JobApi.deleteJobPosting`, `SecurityConfig` | Confirmed, and reproduced by `AccessControlTest` on the old code (candidate got 204). **Fixed**: role rule, owner-scoped lookup (`findByIdAndCompanyId` / `findByIdAndHiringManagerId`), 404 for someone else's job. `SecurityConfig` now ends in `denyAll()`, so a forgotten route is closed |
| S4 | Unscoped `deleteJobApplication(Long id)` exists next to the scoped version. | `JobApplicationService` | **Fixed**: it had no callers; removed. Candidate-side reads and deletes now use `findByIdAndCandidateId` |
| S11 | **`/api/departments` POST/PATCH/DELETE had no role or ownership check.** Any logged-in user could delete a department (cascading to its hiring managers), move it to another company, or create one under any company. Found while fixing S3. | `DepartmentApi`, `DepartmentService` | **Fixed**: COMPANY only, scoped to the caller's own company, `companyId` in the body is ignored. Covered by `AccessControlTest` |
| S12 | **Hiring-manager signup accepts any `departmentId`**, so anyone can become a manager of any company and post jobs under it. A hiring manager could also `PATCH` themselves into another company's department (the PATCH is fixed; signup is not). | `HiringManagerLoginApi`, `HiringManagerService.addHiringManager` | Open: needs an invite or approval design |
| S5 | **Malformed or expired token causes a 500, not 401.** In `JwtFilter`, `extractClaim` runs outside the `try` block, so `ExpiredJwtException` / `MalformedJwtException` escape the filter. | `JwtFilter.doFilterInternal` | **Fixed** on `feature/jwt-refresh`: expired and malformed tokens now return 401 (`token_expired` / `invalid_token`); unauthenticated requests are 401 instead of 403. |
| S6 | `/migrate-pass` was `permitAll`; `TestController` / `TestMain` were leftovers. | `SecurityConfig` | **Fixed**: the endpoint, `TestController` and `TestMain` are removed. |
| S7 | No rate limiting on `/login/**` and `/signup/**`, so credential stuffing and signup spam are open. Signup sends an email, which makes spam worse. | `security/ratelimit` | **Fixed for login and signup** on `feature/rate-limiting`: per-IP and per-email token buckets in Redis, configurable, fail-open. Per-user, refresh and search limits are still open. |
| S8 | JWT lives 24h, has no refresh token and no revocation, so a leaked token is valid for a day. | `app.jwt.expirationMs`, `JwtService` | **Fixed** on `feature/jwt-refresh`: 15-minute access token + rotating Redis-backed refresh token (7-day absolute), logout and logout-everywhere. See "Refresh tokens" in `docs/auth-and-security.md` (docs branch). |
| S9 | Default profile had `show-sql: true` and `logging.level.org.springframework.security: DEBUG`, which distorts load tests (you would measure logging, not your app). | `application.yaml` | **Fixed**: the committed default is `show-sql: false` and security logging `INFO`. Opt back in per machine from `application.local.yaml`. |
| S10 | `GET /api/post-job/filter` took a `@RequestBody`. Many proxies, CDNs and clients drop bodies on GET. | `JobApi` | **Fixed**: the GET handler is removed; `POST /api/post-job/filter` (already what the frontend uses) is the only one. |

### 0.2 Database and query problems (these decide your scaling ceiling)

| ID | Finding | Evidence | Status |
|----|---------|----------|--------|
| D1 | **Job search cannot use indexes.** `LIKE '%text%'` on `lower(title)`, `lower(company.name)`, `lower(city/state/country)`. A leading wildcard on a function expression forces a sequential scan. | `JobCriteriaApiRepo.buildPredicates` | Confirmed |
| D2 | **Every search runs two heavy queries** (the page, then `countDistinct`) with the same joins, plus `DISTINCT`. The count alone can cost more than the page. | `getJobCards` + `getJobCardsCount` | Confirmed |
| D3 | **Offset pagination** (`setFirstResult`). Deep pages get slower linearly. | `getJobCards` | Confirmed |
| D4 | Default sort is `postedAt ASC` (oldest first, likely a bug) with **no tiebreaker**. Rows with the same timestamp can repeat or vanish between pages. | `getJobCards` | Confirmed |
| D5 | **Missing index on `job_applications.job_posting_id`.** The only index is on `candidate_id`; the unique constraint leads with `candidate_id`, so it doesn't help. Postgres does not index foreign keys automatically. `countByJobPostingId` and `findForJobWithCandidate` will scan the table. | `JobApplication` `@Table` | Confirmed (verify with `EXPLAIN`) |
| D6 | No index supports the main browse query (`status = 'OPEN' ORDER BY posted_at DESC`). | `JobPosting` indexes | Confirmed |
| D7 | **N+1 in `findApplicants`.** The query fetches skills, but `candidate.getCandidateExperiences()` is lazy and read per applicant, and each experience reads role and company. A job with 5,000 applicants means thousands of queries. | `JobApplicationService.findApplicants` | Confirmed |
| D8 | **N+1 when posting a job.** For each interested candidate it calls `candidateRepo.findById` in a loop. | `JobPostingService.createJobPosting` | Confirmed |
| D9 | **Unbounded list endpoints** with collection fetch-joins: `findWholeObjectGraphByCompanyId`, `...ByHiringManagerId`, `findForCandidate`, `findForJobWithCandidate`. | repos above | Confirmed |
| D10 | **Notifications are computed from the applications table on every read** (`notificationsForCandidate` loads every application with job and company joins). If the frontend polls, this is a repeated heavy query per user. | `JobApplicationService` | Confirmed (verify frontend polling) |
| D11 | **Deleting a job loads and deletes every application row-by-row** (`cascade = ALL, orphanRemoval = true`). A popular job turns one DELETE into thousands of statements and a long transaction. Deleting also destroys candidates' application history. **Also:** deleting a job whose applications have interview rounds fails on the `job_rounds` foreign key (seen in `AccessControlTest` against the seeded data), because `JobApplication` does not cascade to its rounds. | `JobPosting.jobApplications` | Confirmed |
| D12 | `@ManyToOne` on `JobApplication.candidate` / `jobPosting` and most other associations are **EAGER by default** (only `resume` is `LAZY`). Expect hidden joins and extra selects. | models | Confirmed |
| D13 | **Resume text is stored in the `Resume` row** and the entity is loaded whole when listing resumes. Listing a candidate's resumes pulls all extracted text. The comment in `findApplicants` shows this is already known. | `ResumeService`, `Resume` | Verify column type |
| D14 | `ddl-auto: update` in prod. There are no migrations, no rollback path, and Hibernate will never drop or fix columns. | `application-prod.yaml` | Confirmed |
| D15 | `spring.jpa.open-in-view` is not set (Spring Boot default is `true`), so a DB connection can stay checked out while the response is serialized. With a Hikari pool of 10 this limits throughput. | `application.yaml` | Verify in prod config |
| D16 | Pool size 10 against Tomcat's default 200 request threads. Under load, 190 threads wait on 10 connections (look for `Connection is not available`). | `application.yaml` | Confirmed |
| D17 | User-created skills and roles (`createSkills`, `createRoleName`) use check-then-insert (`findByName` then `save`). That is a race on concurrent requests, and case/whitespace variants will create duplicates unless the DB constrains them. | `JobPostingService.getJobPosting`, `SkillService` | Verify unique constraints |

### 0.3 Concurrency and correctness

| ID | Finding | Evidence | Status |
|----|---------|----------|--------|
| C1 | **Applying twice returns a 500.** Duplicates are only stopped by the DB unique constraint, so a double-click or retry surfaces as `DataIntegrityViolationException`. There is no idempotent handling. | `JobApplicationService.apply` | Confirmed (verify HTTP status) |
| C2 | **Status updates have no optimistic lock** (no `@Version`), so two hiring managers can overwrite each other silently. There is also no state machine: `REJECTED -> OFFER` is allowed. | `updateStatus` | Confirmed |
| C3 | **Emails are sent from inside the DB transaction.** `@Async` fires before commit, so a rolled-back application can still send "Application received". | `apply()` calls `emailService` | Confirmed |
| C4 | **The custom `emailExecutor` is probably unused.** `EmailServiceImpl` uses plain `@Async` with no `"emailExecutor"` qualifier, and the bean's declared type is `Executor`, not `TaskExecutor`. Emails likely run on Spring Boot's default executor. | `AsyncConfig`, `EmailServiceImpl` | Verify: check thread names in logs for the `EMAIL-` prefix |
| C5 | **No delivery guarantees for email.** There are no retries, no dead-letter handling, and failures are lost. Fan-out in `createJobPosting` sends one email per interested candidate, and Gmail SMTP has low daily limits. If the executor queue (100) fills, a `RejectedExecutionException` can fail the job-posting request. | `JobPostingService`, `AsyncConfig` | Confirmed / Verify |
| C6 | **Resume upload holds a DB transaction open while parsing and writing disk.** `ResumeService.upload` is `@Transactional` and runs Tika parsing and file I/O inside it. A few slow uploads can use all 10 connections. | `ResumeService.upload` | Confirmed |
| C7 | Deleting a resume removes the row but **not the file** (orphaned files on disk). | `ResumeService.delete` | Confirmed |
| C8 | Download path calls `getResumeEntity` three times (three queries) per request. | `FileUploadApi.downloadResume` | Confirmed |

### 0.4 Architecture blockers for running more than one instance

| ID | Finding | Why it blocks scaling |
|----|---------|----------------------|
| A1 | **Resumes are stored on the local disk** (`LocalStorageService`, path relative to the working directory). With two app instances, an upload on A is a 404 on B. | Cannot run N instances behind a load balancer |
| A2 | **Every authenticated request hits the database**: `JwtFilter` calls `loadUserByUsername` per request, and the token is parsed three times (`extractClaim` ×2 + `isTokenValid`), each re-decoding the base64 key. | DB load grows linearly with traffic even for cheap endpoints |
| A3 | Catalog endpoints (`/api/catalog/skills`, `roles`, `industries`) do `findAll()` on every call, uncached, unauthenticated, unpaginated. | Cheap to attack and cheap to fix |
| A4 | Single EC2 box, `systemd`, DB likely co-located, no health-based restart or zero-downtime deploy. | Single point of failure |
| A5 | **Observability is close to zero.** Only `health` is exposed in prod, there are no metrics, no tracing and no correlation IDs. | You cannot do the rest of this plan without it |
| A6 | Tests: only the default context-load test. | Refactoring for scale without tests is how you break things |

### 0.5 Verify before you trust this list

Do these checks first. They take under an hour and turn "Verify" into "Confirmed":

```sql
-- D5: does the applicants query scan the table?
EXPLAIN (ANALYZE, BUFFERS) SELECT * FROM job_applications WHERE job_posting_id = 42;

-- D1/D6: what does a typical search plan look like?
EXPLAIN (ANALYZE, BUFFERS)
SELECT j.id FROM job_postings j JOIN companies c ON c.id = j.company_id
WHERE j.status = 'OPEN' AND (lower(j.title) LIKE '%java%' OR lower(c.name) LIKE '%java%')
ORDER BY j.posted_at LIMIT 20;

-- D17: do skills/roles have unique constraints?
\d skills
\d roles
```

- C1: `curl` the apply endpoint twice with the same candidate and job. Record the status code.
- C4: apply for a job and read the log. Is the thread named `EMAIL-1` or `task-1`?
- D7/D8: set `spring.jpa.properties.hibernate.generate_statistics=true`, call `findApplicants` on a job with 200 applicants, and count statements.
- D10: open the frontend with the Network tab and see whether notifications poll.
- S3: log in as a candidate and `DELETE /api/post-job/<id>` on someone else's job (use a throwaway DB).

> Write each result into the experiment log (Phase 1.4). Turning guesses into numbers is the actual skill here.

---

## Phase 1 — Baseline: make the system measurable

Nothing below is worth doing until this is in place.

### 1.1 Fix the must-fix items first
S1 (rotate every leaked secret and move config to env vars, then remove files from git history or at least untrack them), S2, S3, S5, S6, S9. These are cheap, and S1/S3 are real vulnerabilities. Learn: `git filter-repo`, 12-factor config, method-level authorization (`@PreAuthorize`), resource ownership checks.

### 1.2 Realistic data
A data generator (script, not `../scripts/seed.sql`) with controllable size:

| Table | Small | Medium | Large |
|-------|-------|--------|-------|
| companies | 1k | 10k | 50k |
| job_postings | 50k | 500k | 2M |
| candidates | 100k | 1M | 5M |
| job_applications | 500k | 5M | 25M |

Make it **skewed**, because real data is: a few jobs get thousands of applicants, most get a handful. Use `COPY` or JDBC batches, not the REST API. Learn: Zipf-like distributions, `COPY`, why uniform fake data hides hot-row problems.

### 1.3 Instrumentation
- **Postgres**: enable `pg_stat_statements`, `log_min_duration_statement=200ms`, and `auto_explain`.
- **App**: Micrometer + Actuator `metrics`/`prometheus` (secure it), Hikari pool metrics (active, pending, timeout), Hibernate statistics, a request-ID filter that puts a correlation ID in every log line.
- **JVM**: Java Flight Recorder or `async-profiler` for CPU and allocation; GC logs.
- **Dashboards**: Prometheus + Grafana via Docker Compose.
- Turn `show-sql` off. Keep security logging at INFO for load tests.

### 1.4 Load tests and an experiment log
Use k6 (JS, easy) or Gatling (Scala/Java). Scenarios, each with a target:

| Scenario | Mix | Initial target (adjust after baseline) |
|----------|-----|-----------------------------|
| Browse/search | 70% search, 20% job detail, 10% catalog | p95 < 300 ms |
| Candidate flow | login → search → view → upload resume → apply | p95 < 800 ms |
| Hiring flow | login → my jobs → applicants → update status | p95 < 800 ms |
| Spike | 10× normal load for 60 s | error rate < 1% |
| Soak | steady load, 2 h | no memory/connection growth |

Keep a log, one entry per experiment. This is your learning artifact:

```
### EXP-007  Add index on job_applications(job_posting_id)
Hypothesis:   applicants query is a seq scan; index will cut it from ~900 ms to <20 ms
Change:       CREATE INDEX CONCURRENTLY ...
Load:         scenario "hiring flow", 50 VUs, medium dataset
Before:       p50 / p95 / p99, RPS, DB CPU, errors
After:        p50 / p95 / p99, RPS, DB CPU, errors
Conclusion:   what actually changed, and what surprised me
Next bottleneck: ...
```

**Exit criteria:** you have a baseline table for every scenario, and a "top 5 slowest queries" list from `pg_stat_statements`.

---

## Phase 2 — Fix the database layer (biggest wins, lowest infrastructure)

Fixes: D1–D17, C1, C2, C6.

1. **Migrations**: Flyway, baseline the current schema, turn `ddl-auto` to `validate`. Do one zero-downtime change as practice (add nullable column → backfill → add constraint `NOT VALID` → validate).
2. **Indexes**: `job_applications(job_posting_id, applied_at DESC)`, a partial index `job_postings(posted_at DESC) WHERE status = 'OPEN'`, and unique/lowercase indexes for skills and roles. Use `CREATE INDEX CONCURRENTLY`. Prove each with `EXPLAIN ANALYZE`.
3. **Kill N+1**: `@EntityGraph` / fetch joins / batch fetching (`hibernate.default_batch_fetch_size`) / DTO projections. Assert query counts in a test.
4. **Make associations LAZY**, then fix what breaks.
5. **Pagination**: replace offset with **keyset (cursor) pagination** `(posted_at, id) < (?, ?)`. Remove the `COUNT` (return "has next page"), or cache an approximate count. Add the missing tiebreaker. Compare page 1 vs page 5000 before and after.
6. **Move resume text** to a separate table or column loaded on demand (D13).
7. **Soft-delete or close jobs** instead of cascading deletes (D11); archive applications.
8. **Concurrency**: idempotent apply (catch the unique violation and return the existing application, or `INSERT ... ON CONFLICT DO NOTHING`), `@Version` on `JobApplication`, a status transition table (state machine), unique constraints for skills/roles with upsert.
9. **Connection management**: set `open-in-view: false`, size Hikari with a reason (see "pool sizing" below), take Tika parsing and disk I/O out of the transaction.

Study: B-tree vs the access patterns you actually have (composite index column order, partial indexes, covering indexes), reading `EXPLAIN` (seq scan vs index scan vs bitmap, buffers, rows estimated vs actual), MVCC and why long transactions hurt, isolation levels, `SELECT ... FOR UPDATE SKIP LOCKED`, "pool sizing" (HikariCP wiki: "About Pool Sizing").

**Exit criteria:** search p95 falls well below baseline on the *large* dataset; query count per request is asserted in tests; `pg_stat_statements` top list no longer has a seq scan on a big table.

---

## Phase 3 — Search and caching

Fixes: D1, D10, A2, A3.

1. **Postgres full-text search first**: `tsvector` column on jobs (title + description + company name), GIN index, `websearch_to_tsquery`, ranking with `ts_rank`. Also try `pg_trgm` for fuzzy/prefix. Measure it against `LIKE`.
2. **Then a search engine** (OpenSearch/Elasticsearch) *only if* you can name what Postgres FTS couldn't do (facets at scale, relevance tuning, typo tolerance). The learning is in keeping it in sync, which leads to Phase 4's outbox.
3. **Redis cache**: catalog data, job-detail pages, search results for common filters. Practice cache-aside, TTL with jitter, stampede protection (single-flight / lock), invalidation on write, and negative caching. Add a hit-rate metric; a cache without one is a guess.
4. **Cut per-request auth cost (A2)**: parse the JWT once, trust the signed claims for identity/roles, and only hit the DB (or a short-lived cache) for what needs freshness. Learn the trade-off: stateless tokens vs the ability to revoke.
5. **Rate limiting**: token bucket in Redis (Lua script or Bucket4j), per-IP on `/login`/`/signup` and per-user on `apply`/upload. Return `429` with `Retry-After`.
6. **Auth hardening**: short-lived access token + rotating refresh token, a revocation list or token version, signing-key rotation (`kid` header).
7. **HTTP caching**: `ETag` / `Cache-Control` for catalog and public job pages, which also makes a CDN useful.

Study: GIN vs GiST, text-search configs, cache invalidation patterns, the thundering herd, Redis data structures and eviction policies, token bucket vs sliding window.

**Exit criteria:** catalog and job-detail load drops to near-zero DB queries in steady state; you can show cache hit rate and the p95 effect; login brute force is throttled.

---

## Phase 4 — Async and event-driven work

Fixes: C3, C4, C5, D8, D10, A1 (partly).

1. Decide the broker deliberately. **RabbitMQ** suits task queues (email, retries, DLQ). **Kafka** suits an ordered, replayable event log. Hirely has both use cases, so pick one for each and write down why.
2. **Transactional outbox**: in the same DB transaction as the business write, insert an `outbox_events` row; a relay publishes it (poller with `SKIP LOCKED`, or Debezium CDC). This removes C3 (no event for a rolled-back application) and the "DB committed but publish failed" gap.
3. **Events**: `ApplicationSubmitted`, `ApplicationStatusChanged`, `JobPosted`, `ResumeUploaded`.
4. **Consumers** (all idempotent, since delivery is at-least-once): email sender with retry + exponential backoff + dead-letter queue, notification writer (replaces D10 by storing notifications as rows, with an unread index), search indexer, analytics counter.
5. **Fan-out done right** for `JobPosted`: one event, then paginate through interested candidates in the consumer in batches, rather than a loop inside the request.
6. **Resume pipeline**: upload straight to object storage with a presigned URL, emit `ResumeUploaded`, a worker parses with Tika and stores the text. The request thread never parses a file.
7. **Matching/recommendations** as a consumer: start as a batch SQL job (skill overlap score), later incremental.

Study: delivery semantics (at-most/at-least/exactly-once and why "exactly once" is really idempotence), the dual-write problem, consumer groups and partitions (ordering per key), backpressure, poison messages, the saga pattern.

**Exit criteria:** you can kill the email worker, keep applying for jobs, restart the worker, and see all emails delivered once. A failing email never fails the apply request.

---

## Phase 5 — Make it stateless and run N instances

Fixes: A1, A4.

1. **Object storage for resumes** (S3, or MinIO locally). Store the object key, not a filesystem path. Serve downloads via short-lived presigned URLs. Clean up objects on delete (C7), ideally via an event.
2. Containerize (Dockerfile with layered jars, non-root user, health check). `docker compose` runs: 3 app replicas, Nginx/HAProxy, Postgres, Redis, broker, Prometheus, Grafana.
3. **Load balancer**: round-robin vs least-connections, health checks, connection draining. Kill an instance mid-load-test and watch the error rate.
4. **Postgres**:
   - PgBouncer (transaction pooling) in front of Postgres. Learn which features break under transaction pooling (session-level prepared statements, `SET`).
   - **Read replica**, with reads routed via `@Transactional(readOnly = true)`. You *will* hit replication-lag bugs ("I applied, but my applications list doesn't show it"). Fix with read-your-writes (route that user to the primary briefly).
   - **Partition** `job_applications` (by `applied_at` range or `job_posting_id` hash). Measure what it helps (pruning, vacuum, retention) and what it doesn't.
5. **Zero-downtime deploys**: rolling update, backward-compatible migrations (expand/contract), graceful shutdown (`server.shutdown=graceful`).
6. **CI/CD** replacing manual EC2 steps: build, test, image, deploy, smoke test.

Study: 12-factor, connection pooling math (many app instances × pool size vs Postgres `max_connections`), replication (streaming, lag, failover), partition pruning, expand/contract migrations.

**Exit criteria:** `kill -9` one of three instances during a load test with under 1% errors and no lost uploads; a deploy causes no failed requests.

---

## Phase 6 — Resilience

1. **Timeouts everywhere** (HTTP clients, JDBC, Redis, broker). Most outages start with a missing timeout.
2. **Resilience4j**: circuit breaker, retry with jitter (and only for idempotent calls), bulkhead, rate limiter.
3. **Graceful degradation**: if Redis is down, serve from the DB (slower, not broken). If search is down, fall back to Postgres FTS.
4. **Fault injection** (Toxiproxy or `tc`): add 500 ms latency to the DB, drop Redis, fill the broker queue, then check the dashboard tells you what happened.
5. **Backpressure**: bounded queues, reject early with `503`/`429`, load shedding.
6. Optional: **virtual threads** (`spring.threads.virtual.enabled=true`, Java 21). Benchmark platform vs virtual threads on the blocking-heavy endpoints, and watch for pinning and for the DB pool becoming the new limit.

Study: "retry storms", the metastable-failure idea, idempotency keys for retried writes, SLO/error-budget thinking.

**Exit criteria:** each injected failure has a written expected behaviour, and the system matched it.

---

## Phase 7 — Operability and stretch topics

- **Observability**: OpenTelemetry tracing across app → DB → broker, structured JSON logs with trace IDs, RED metrics (rate, errors, duration) per endpoint, alerts on SLO burn instead of CPU.
- **Kubernetes** (kind/minikube): Deployments, readiness vs liveness, HPA on RPS or queue depth, PodDisruptionBudget, resource requests/limits. The JVM and container memory limits are a classic gotcha.
- **Multi-tenancy**: Postgres row-level security for company isolation.
- **Selective service split**: pull out only what has a different scaling profile (notifications, search indexing, resume processing). Document what you gained and what you paid (network calls, distributed tracing, data ownership, saga for cross-service writes). It is fine to conclude the monolith was enough.
- **Capacity planning**: from your measurements, write "one instance handles X RPS at p95 Y; for 10× traffic we need ...".

---

## Suggested order and rough effort

| Order | Phase | Why this order |
|-------|-------|----------------|
| 1 | 0 verify checks + 1.1 must-fix | Cheap, and S1/S3 are real vulnerabilities |
| 2 | 1.2–1.4 baseline | Everything later is compared to this |
| 3 | Phase 2 (database) | Largest improvement for the least infrastructure |
| 4 | Phase 3 (search, cache, auth) | Builds on clean queries |
| 5 | Phase 4 (events) | Needs the outbox, which needs good transactions |
| 6 | Phase 5 (stateless, N instances) | Needs object storage and events done first |
| 7 | Phase 6–7 | Hardening and polish |

Phases 1–3 alone are a solid portfolio story and cover most backend interview material
(indexing, N+1, pagination, caching, rate limiting).

---

## Reading list

- *Designing Data-Intensive Applications* — Kleppmann (replication, partitioning, transactions, streams). Use it as a companion to Phases 2, 4 and 5.
- Use The Index, Luke (use-the-index-luke.com) — index design and keyset pagination.
- PostgreSQL docs: `EXPLAIN`, `pg_stat_statements`, text search, partitioning, `SKIP LOCKED`.
- HikariCP wiki: "About Pool Sizing".
- Vlad Mihalcea's blog — Hibernate N+1, fetching, batching, locking.
- *Release It!* — Nygard (timeouts, circuit breakers, bulkheads). Companion to Phase 6.
- Google SRE book: SLOs, error budgets, overload handling.
- Brendan Gregg's USE method for finding the bottleneck.

## Definition of done for the whole plan

- Every claim in the experiment log has a before/after number.
- Phase 0's list is closed: each item is fixed, or consciously accepted with a reason.
- You can explain, for each component you added, which measured problem it solved and what it cost.

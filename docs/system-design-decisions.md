# System Design Decisions

The notable design decisions in Hirely: what was chosen, why, what it costs, and where it lives.
This is the "why" document. For the mechanics see [`auth-and-security.md`](auth-and-security.md) and
[`orm-architecture.md`](orm-architecture.md); for what to fix next see [`scale.md`](scale.md).

Each entry has: **Decision**, **Why**, **Trade-off**, **Where**. Where git history shows when a feature landed, the commit is noted.
Trade-offs marked *(unverified)* are reasoned from the code but were not run-tested.

---

## 1. One identity abstraction over three account tables

**Decision.** Candidates, companies and hiring managers live in separate tables. They are unified at runtime as `CustomUserDetails` and addressed as the pair
(`AccountType`, id). A `UserDetailsServiceFactory` picks the right table from the token's `type` claim, and each login endpoint has its own `DaoAuthenticationProvider`.

**Why.** The three kinds of account have different data and different lifecycles (a company owns departments, a candidate owns resumes). A single polymorphic
`users` table would be full of nullable columns. Separate tables keep each model clean.

**Trade-off.** Every place that handles identity must carry the type with the id. Email uniqueness is per table, so the same email can exist as a candidate and a
company; `companies.email` / `hiring_managers.email` aren't even unique within their own table yet. Three login endpoints and three providers is more wiring than one.

**Where.** `security/details/*`, `config/SecurityBeanConfig`, `apis/login/*`. Landed with the JWT work (`5ceb940`).

## 2. Stateless JWT instead of server sessions

**Decision.** Login returns a signed JWT (24 h, HMAC). The server keeps no session. `JwtFilter` authenticates every request from the `Authorization` header.

**Why.** Simple to deploy (no session store), works across the Vercel frontend and the EC2 API on different origins, and horizontally scalable in principle.

**Trade-off.** There is **no revocation or refresh**, so a leaked token works until it expires and "logout" is only client-side. The filter also still hits the DB on every request to
load the user, so the statelessness is partial: the token proves identity, but the DB confirms the account still exists. Tokens sit in `localStorage` (XSS-readable).

**Where.** `security/JwtService`, `security/JwtFilter`, `Frontend/src/lib/role.tsx`. (`5ceb940`)

## 3. Authorization in three layers + "/me" endpoints

**Decision.** (1) coarse URL rules in `SecurityConfig`, (2) `CurrentUser.require(...)` account-type checks in controllers, (3) ownership enforced in services or by
**owner-scoped queries** (`findByIdAndCandidateId`). For self-service resources there are two routes: `/me` (identity taken from the token) and `/{id}` (guarded by `CurrentUser.requireId`).

**Why.** Defence in depth: a missed URL rule doesn't expose data. Scoping the query by owner removes the load-then-check gap and makes "not yours" look like "not found". `/me` endpoints make it
impossible to pass someone else's ID in the first place; the frontend uses them.

**Trade-off.** The checks are by hand, per endpoint, so each new endpoint can forget one. Known holes: `DELETE /api/post-job/{id}` and `GET /api/hiring-managers/{id}` have no ownership check.
Method-level security (`@PreAuthorize`) isn't used; it would centralise this.

**Where.** `security/CurrentUser` (introduced in `c5c8892`), `service/job/JobApplicationService.assertCanManage`, `repository/candidate/ResumeRepo`.

## 4. Dynamic job search through the Criteria API, projected straight to DTOs

**Decision.** Job search accepts a `JobFilterRequest` (title, company IDs, role, location parts, skills, work mode, job types, salary range, posted-after, sort field/order) and builds the query
at runtime with the JPA Criteria API in `JobCriteriaApiRepo`. It selects directly into `JobCard` via `cb.construct`, always filters `status = OPEN`, and returns a Spring `Page`
(a second `countDistinct` query supplies the total).

**Why.** Many optional filters make a fixed set of repository methods explode combinatorially. Building predicates only for the filters supplied keeps one code path. Projecting to
`JobCard` skips hydrating whole `JobPosting` graphs for a list view.

**Trade-off.** Two heavy queries per search; `LIKE '%text%'` on `lower(...)` can't use B-tree indexes; offset pagination slows on deep pages; default order is oldest-first with no tiebreaker; the skill
filter matches **any** skill, not all. An earlier Spring Data `Specification` attempt (`JobSpecification`) was abandoned and is dead code that wouldn't run as written.
The endpoint is also exposed as both `GET` (with a request body, which many proxies drop) and `POST`; the frontend already uses `POST`, so the `GET` variant can be removed.

**Where.** `repository/specifications/jobPosting/JobCriteriaApiRepo`, `apis/job/JobApi`, `service/job/JobPostingService.getPage`. (`83fa149`)
The planned improvement path (keyset pagination, Postgres full-text search, indexes) is in [`scale.md`](scale.md) phases 2–3.

## 5. Pluggable file storage + defensive upload pipeline

**Decision.** `StorageService` is an abstract class; `LocalStorageService` (`@Service("localStorage")`) is the only implementation and `ResumeService` injects it by qualifier.
Uploads are validated (size, declared type, `..` in name, **Tika content sniffing**), stored as `<UUID>.<ext>` on local disk, and the text is extracted with Tika at upload time and saved with the resume row.
Resume bytes are served back through an authenticated endpoint, never as a static path.

**Why.** The abstraction is the seam for swapping disk for S3/MinIO later without touching callers. UUID names stop path-traversal and name collisions. Extracting text up front sets up future
search and matching over resume content.

**Trade-off.** Local disk **blocks running more than one app instance** (an upload on instance A is a 404 on B) and ties resumes to the EC2 box's lifecycle. The upload method holds a DB transaction
open while Tika parses and the file is written, and parses the file *before* validating it. Deleting a resume leaves the file behind. Extracted text is loaded whenever the entity is.

**Where.** `service/storage/*`, `service/valid/FileValidationService`, `apis/resumes/FileUploadApi`, `models/utils/Resume`. (`fd74cf0`)

## 6. Asynchronous, fire-and-forget email

**Decision.** `EmailService` is an interface; `EmailServiceImpl` builds HTML mail and sends it via Spring Mail (Gmail SMTP) on `@Async`. `AsyncConfig` defines a bounded `emailExecutor`
(2 core / 5 max threads, queue of 100, `EMAIL-` prefix). Triggers: welcome on signup, "application received" on apply, and "new job in your interest" when a job is posted for a role that candidates opted into
(`CandidateInterests`, created when a candidate applies with `alerts = true`).

**Why.** SMTP is slow and flaky; a request shouldn't wait on it. A bounded pool stops email from consuming unlimited threads.

**Trade-off.** Delivery is best-effort: failures are caught and printed to stderr, with no retry, queue or dead-letter. Emails are triggered from **inside** the DB transaction, so a rolled-back write can still send mail.
Posting a job loops over interested candidates and does a `findById` per candidate (N+1) inside the request. If the bounded queue fills, `@Async` submission can throw. It is **unverified** whether `@Async` actually uses
`emailExecutor` (the annotation names no executor): check log thread names for the `EMAIL-` prefix.
The proper fix is a transactional outbox plus a consumer (see [`scale.md`](scale.md) phase 4).

**Where.** `service/email/*`, `config/AsyncConfig` (both added in `2c2179c`), `service/job/JobPostingService.createJobPosting`, `models/candidate/CandidateInterests`.

## 7. Notifications are derived, not stored

**Decision.** There is no `notifications` table. `GET /api/notifications/me` computes notifications on demand from the candidate's applications (`JobApplicationService.notificationsForCandidate`):
one notification per application, titled by its current status.

**Why.** It's the cheapest thing that works: no new table, no fan-out writes, no sync problem.

**Trade-off.** It can only reflect *current* status (no history, no read/unread state, no non-application events) and re-runs a joined query on every read; if the frontend polls it, that cost repeats per user.

**Where.** `apis/NotificationApi`, `service/job/JobApplicationService`.

## 8. Uniform error contract

**Decision.** `GlobalExceptionHandler` (`@RestControllerAdvice`) turns domain exceptions into a single `ErrorResponse` shape: `EntityNotFoundException`→404, `InvalidFileException`→415,
`EmptyFileException`→400, `PayloadTooLargeException`→413, and every authentication failure → 401 with a **generic** message. Ownership and role failures use `ResponseStatusException` (401/403/400).

**Why.** One shape means one error-parsing path in the frontend, and the generic login message avoids revealing which emails are registered.

**Trade-off.** Coverage is narrow: no handler for validation failures (`MethodArgumentNotValidException`), unique-constraint violations (so a double "apply" returns a 500), or Spring's multipart size limit.
The frontend's parser reads `message` or `error` from the body to cope with the two shapes in use.

**Where.** `exceptions/*`, `dto/error/ErrorResponse`, `Frontend/src/lib/api.ts`.

## 9. Compile-time mapping and DTO records

**Decision.** Controllers exchange Java `record` DTOs; MapStruct generates entity↔DTO mappers at compile time. Where the mapping needs logic (e.g. `JobPostingMapper`) the mapper is an abstract class with hand-written methods.

**Why.** Keeps entities (password hashes, lazy graphs) off the wire; mapping errors surface at compile time with no reflection cost.

**Trade-off.** More classes to maintain; Lombok + MapStruct annotation-processor ordering is fragile (the `lombok-mapstruct-binding` dependency exists for this reason).

**Where.** `dto/`, `mappers/`, `pom.xml` (`annotationProcessorPaths`).

## 10. Sequence-based IDs with a block allocator, and batching on

**Decision.** All entities use `SEQUENCE` ids with `allocationSize = 50`; Hibernate batches (`batch_size 25`, `order_inserts`, `order_updates`) and the dev JDBC URL sets `reWriteBatchedInserts=true`.

**Why.** Sequence IDs allow JDBC batching (identity columns don't) and avoid a round trip per insert, which matters for the seed and bulk paths.

**Trade-off.** IDs have gaps and jump by 50 after restarts; the seed script resets sequences explicitly. `seed.sql` hard-codes the sequence names.

**Where.** `models/**`, `application*.yaml`, `scripts/seed.sql`.

## 11. Configuration, profiles and deployment topology

**Decision.** Two Spring profiles: default (dev, port 8081, in-file values) and `prod` (port 8080, everything secret from environment variables injected by systemd). Deployment is
Vercel (TanStack Start SSR frontend) → HTTPS → Nginx (TLS via Certbot) → Spring Boot on `localhost:8080` → PostgreSQL on the same EC2 `t3.micro`, JVM capped at `-Xmx400m`. Actuator exposes only
`health` in prod.

**Why.** Cheapest viable topology for a portfolio project: one small box, free TLS, serverless frontend.

**Trade-off.** Single point of failure (app, DB and uploads share a host), no zero-downtime deploys, and the **dev profile's `application.yaml` is tracked in git with real secrets in it** (rotate them).
Hibernate `ddl-auto: update` manages the production schema, so there are no migrations or rollbacks.

**Where.** `src/main/resources/application*.yaml`, [`README.md`](../README.md) (deployment, systemd unit, env vars).

## 12. Frontend: SSR app with a single API client

**Decision.** TanStack Start (SSR on Vercel/Nitro), file-based routes, TanStack Query for server state, one `request()` wrapper in `lib/api.ts` that injects the JWT, centralises error parsing, and on
401/403 clears auth and redirects to sign-in. Role-based routing is driven by a React context (`lib/role.tsx`) that reads the token's `type` and `exp`. A CSRF middleware protects server functions, and an error
middleware renders a safe 500 page. The API URL is a build-time variable (`VITE_API_URL`).

**Why.** SSR gives fast first paint and SEO for public job pages; one client means auth and error behaviour are consistent.

**Trade-off.** Client-side role checks are UX only (the API is the real gate). Treating **403 like 401** logs a user out whenever an ownership check fails. Backend and frontend DTO shapes are mapped by
hand in `lib/api.ts` (`toJob`, `toCompany`), so API changes need edits in both.

**Where.** `Frontend/src/lib/*`, `Frontend/src/start.ts`, `Frontend/src/server.ts`.

## 13. Audit-first scaling plan

**Decision.** Rather than adding Redis/Kafka/Kubernetes up front, [`scale.md`](scale.md) catalogues concrete problems found in the code (S/D/C/A items), then orders fixes by measured payoff:
secrets and correctness first, then DB indexes and query shapes, then caching and search, then async events, then multi-instance.

**Why.** Each piece of infrastructure should be justified by a number from a load test, not by a list.

**Trade-off.** Some "Confirmed" items in that file were read, not executed; the plan's own Phase 0.5 lists the checks that turn "Verify" into "Confirmed".

## 14. Seeding and schema bootstrap

**Decision.** The schema is created by Hibernate on app start. Test data comes from `seed.sql` (12 industries, 15 roles, 40 skills, 25 companies, 100 departments, 200 hiring managers, 200 candidates with 1,200 skills and 400 experiences,
200 resumes, 500 jobs with 2,500 skill requirements, 800 applications, 1,600 rounds, 200 reviews), loaded into the Dockerised Postgres by `scripts/seed-db.sh` (default container `hirely_db`).

**Why.** A dockerised DB plus one script gives a reproducible dev dataset with no local `psql`.

**Trade-off.** The seed **truncates every table** first (the script asks you to type the DB name), and it needs the schema to exist, so the app must have started once. Seeded accounts carry a placeholder
password hash (`$2a$10$seedPasswordHash`) for companies, hiring managers and candidates alike, which isn't valid BCrypt, so **no seeded account can log in**; sign up through the API to get a usable one.
The seeded resume rows also have `stored_path` values like `/resumes/candidate_50.pdf`, which don't exist on disk, so resume downloads for seeded data will return an error.

**Where.** `scripts/seed.sql`, `scripts/seed-db.sh`.

---

## 15. Rate limiting login and signup

**Decision.** Token buckets in Redis, one Lua script per decision, checked per IP and per account email on login and signup. Limits live in config (`app.rate-limit.rules`). Nginx will add a blunt per-IP layer in deployment.

**Why.** Password guessing is per account, not per IP, so only the app (which can read the email) can stop a botnet on one victim; Nginx stops floods before they cost a thread or a bcrypt hash. Redis makes the count shared across instances, and the Lua script makes it atomic.

**Trade-off.** Auth now leans harder on Redis. The limiter deliberately fails open so an outage doesn't block login, but refresh tokens also live in Redis and do not fail open. An attacker can burn a victim's email budget for a few minutes. IP limits can hit users behind one shared NAT.

**Where.** `security/ratelimit/*`, `resources/redis/rate-limit.lua`, [`auth-and-security.md`](auth-and-security.md) §6b.

## Summary table

| # | Decision | Chosen | Main cost |
|---|---|---|---|
| 1 | Identity | 3 tables, 1 principal, typed IDs | Type must travel with every id |
| 2 | Auth | Stateless JWT | No revocation; DB hit per request |
| 3 | Authorization | URL rules + `CurrentUser` + owner-scoped queries | Manual; some endpoints missed |
| 4 | Job search | Criteria API → DTO projection | Seq scans, 2 queries, offset paging |
| 5 | Files | Storage abstraction, local disk, Tika | Single-instance only |
| 6 | Email | `@Async`, bounded pool | No retries; sent inside transactions |
| 7 | Notifications | Derived from applications | No history; repeated heavy read |
| 8 | Errors | Central handler, generic auth errors | Narrow coverage |
| 9 | Mapping | Records + MapStruct | More classes |
| 10 | IDs | Sequences, block 50, batching | Gaps in IDs |
| 11 | Deploy | Vercel + EC2 + Nginx + systemd | Single point of failure |
| 12 | Frontend | SSR + single API client | 403 logs users out |
| 13 | Scaling | Measure first | Needs the experiments run |
| 14 | Seeding | Hibernate schema + `seed.sql` + script | Destructive; seeded users can't log in |
| 15 | Rate limiting | Redis token buckets (IP + email), fail open | Auth leans on Redis; shared-NAT users |

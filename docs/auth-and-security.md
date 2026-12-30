# Auth and Security

How identity, authentication and authorization work in Hirely, and where the gaps are.
Everything here was checked against the code; file paths are relative to `src/main/java/com/sai/hirely/`.
Gaps are listed at the end (section 9) and tracked in more detail in [`scale.md`](scale.md) (items S1–S10).

## 1. The model: three account types, one token scheme

Hirely has **three separate account tables**, not one `users` table with a role column:

| Account type | Table | Entity | Authority |
|---|---|---|---|
| Candidate | `candidates` | `models/candidate/Candidate` | `ROLE_CANDIDATE` |
| Company | `companies` | `models/company/Company` | `ROLE_COMPANY` |
| Hiring manager | `hiring_managers` | `models/company/HiringManager` | `ROLE_HIRING_MANAGER` |

Because IDs are only unique *within* a table, a bare user ID is ambiguous. Every identity therefore
travels as the pair **(`AccountType`, id)**. `AccountType` (`security/details/AccountType`) is
`CANDIDATE | COMPANY | HIRING_MANAGER`, and it is written into the JWT as the `type` claim.

All three are normalised into one principal, `CustomUserDetails` (`id`, `username` = email,
`password` hash, authorities, `type`), so controllers deal with a single type.

## 2. Signup and login

Each account type has its own pair of endpoints in `apis/login/`:

| Account | Login | Signup |
|---|---|---|
| Candidate | `POST /login/candidate` | `POST /signup/candidate` |
| Company | `POST /login/company` | `POST /signup/company` |
| Hiring manager | `POST /login/hiring-manager` | `POST /signup/hiring-manager` |

**Per-type authentication providers.** `config/SecurityBeanConfig` defines three
`DaoAuthenticationProvider` beans (`candidateAuthenticationProvider`, `companyAuthenticationProvider`,
`hiringManagerAuthenticationProvider`), each wired to its own `UserDetailsService`. Each login controller
injects only its own provider with `@Qualifier`. Spring's single `AuthenticationManager` can't
choose a table by endpoint, so the login endpoint decides which table is queried.

**Login flow**

1. Controller validates the body (`@Valid AuthenticationRequest`: `username` must be an email).
2. The type-specific `DaoAuthenticationProvider` loads the account by email and checks the password
   with BCrypt.
3. `JwtService.generateToken(CustomUserDetails)` signs a token.
4. Response: `{ token, username }`. HTTP 200 for login, 201 for signup.

**Signup flow.** The signup controller saves the account (the service BCrypt-encodes the password
and fires an async welcome email), builds a `CustomUserDetails` directly from the saved entity,
and returns a token, so the user is logged in immediately. The signup request DTOs are **not**
`@Valid`-annotated (see gaps).

**Password hashing.** `BCryptPasswordEncoder` with default strength (10), encoding happens in
`CandidateService`, `CompanyService` and `HiringManagerService`. Plaintext is never persisted.

**Login error handling.** `exceptions/GlobalExceptionHandler` maps `BadCredentialsException`,
`InternalAuthenticationServiceException` (what `DaoAuthenticationProvider` wraps "email not found" in)
and any other `AuthenticationException` to **401 with a generic message**
("Invalid email or password"). Wrong email and wrong password are indistinguishable to the caller, so the login
endpoint doesn't reveal which emails exist.

## 3. The JWT

Built with JJWT 0.12.6 in `security/JwtService`.

| Property | Value |
|---|---|
| Signing | HMAC with the Base64-decoded secret (`app.jwt.secret-base64`). Algorithm is chosen by key size (HS256 for 256-bit) |
| Lifetime | `app.jwt.expirationMs` = 86,400,000 ms (24 h) |
| Claims | `sub` = email, `type` = `AccountType`, `userId`, `roles` (list of authority strings), `iat`, `exp` |
| Refresh / revocation | **None.** A token is valid until it expires |
| Secret source | `application.local.yaml` (gitignored, dev) / `JWT_SECRET_BASE64` env var (both profiles reference `${JWT_SECRET_BASE64}`) |

## 4. How a request is authenticated

`security/JwtFilter` (`OncePerRequestFilter`) is inserted before `UsernamePasswordAuthenticationFilter`.

```
Authorization: Bearer <jwt>
   │
   ├─ no header / not "Bearer "  → pass through unauthenticated (public endpoints still work)
   │
   ├─ parse sub + type claims (verifies the signature)
   ├─ AccountType.valueOf(type) → UserDetailsServiceFactory → the right UserDetailsService
   ├─ loadUserByUsername(email)           ← one DB query per authenticated request
   ├─ JwtService.isTokenValid(token, user)  (subject matches, not expired)
   └─ set SecurityContext, continue
       └─ any exception in the lookup/validation block → 401 {"error": "Unauthorized - User not found"}
```

`UserDetailsServiceFactory` is the piece that makes three tables look like one: it switches on
`AccountType` and returns the matching service. Because the `type` claim is signed, a candidate can't
forge `type=COMPANY` to be looked up in the company table.

Controllers receive the principal with `@AuthenticationPrincipal CustomUserDetails user`.

## 5. Authorization: three layers

Access is enforced at three levels, from coarse to fine. A request has to pass all of them.

### Layer 1: URL rules (`security/SecurityConfig`)

`authorizeHttpRequests` rules are evaluated **top to bottom, first match wins**, so specific rules
(`/api/post-job/mine`) must stay above general ones (`/api/post-job/*`).

| Pattern | Who |
|---|---|
| `/login/**`, `/signup/**`, `/error`, `/actuator/**`, `OPTIONS /**` | anyone |
| `GET /api/catalog/**`, `GET /api/skills` | anyone |
| `GET /api/companies`, `GET /api/companies/*`, `GET /api/company-reviews/company/*` | anyone |
| `GET /api/post-job/filter`, `POST /api/post-job/filter`, `GET /api/post-job/*` | anyone |
| `/api/candidates/**`, `/api/candidate-skills/**`, `/api/candidate-experiences/**`, `/api/files/upload/**`, `/api/notifications/**`, `/api/apply/**`, `/api/applications/me/**`, `/api/company-reviews/**` | `CANDIDATE` |
| `/api/companies/me/**` | `COMPANY` |
| `/api/applications/job/**`, `/api/applications/*`, `/api/post-job/mine`, `/api/hiring-managers/**` | `HIRING_MANAGER` or `COMPANY` |
| everything else (e.g. `POST /api/post-job`, `DELETE /api/post-job/{id}`, `PATCH /api/companies/{id}`) | any authenticated user |

The "everything else" row matters: those endpoints rely on layer 2 or 3 to restrict *who*.

### Layer 2: account-type check in the controller (`security/CurrentUser`)

```java
CurrentUser.require(user, AccountType.COMPANY, AccountType.HIRING_MANAGER); // 401 if null, 403 if wrong type
CurrentUser.requireId(user, id);                                            // 403 unless user.id == path id
```

This is what protects the "any authenticated" endpoints, and it duplicates layer 1 on purpose
(defence in depth: a mistake in the URL rules doesn't open the endpoint).

### Layer 3: ownership checks in the service (object-level security)

Knowing someone is a company isn't enough; it has to be **the company that owns this job**.

| Check | Where |
|---|---|
| Manage a job's applicants / change application status / download an applicant's resume | `JobApplicationService.assertCanManage`: `COMPANY` must own the job's company; `HIRING_MANAGER` must be the job's `hiringManager` |
| Read, delete, download a resume | `ResumeRepo.findByIdAndCandidateId`: the query itself is scoped to the candidate, so another candidate's resume ID returns "not found" |
| Read or withdraw an application | `getApplicationDetails` / `deleteJobApplication(id, candidateId)` compare owner to caller (withdraw is only allowed for `REJECTED`) |
| Delete a company review | `CompanyReviewService.deleteReview` compares review author to caller |
| Edit / delete a candidate, company, or hiring manager by `{id}` | `CurrentUser.requireId` in the controller |

Scoping the *query* by owner (`findByIdAndCandidateId`) is the preferred pattern: there is no "load then
check" window and the caller can't distinguish "doesn't exist" from "not yours".

## 6. CORS, CSRF, sessions

- **CORS** (`SecurityConfig.corsConfigurationSource`): origins from `app.cors.allowed-origin`
  (comma-separated, applied as origin *patterns*); methods GET/POST/PUT/PATCH/DELETE/OPTIONS; credentials on;
  preflight cached 1 h. Prod origin is injected via `CORS_ALLOWED_ORIGIN`. The dev default is
  `http://localhost:8080`, while the Vite dev server normally runs on `5173`, so set it when developing.
- **CSRF**: disabled on the API. That is acceptable only because auth is a `Bearer` header, which a
  cross-site form can't attach; there are no auth cookies. The frontend SSR layer
  (`Frontend/src/start.ts`) separately enables TanStack's CSRF middleware for server functions.
- **Sessions**: `SessionCreationPolicy.STATELESS`. No server-side session exists.

## 6b. Rate limiting on login and signup

`POST /login/*` and `POST /signup/*` are limited by `security/ratelimit/` (token buckets in Redis).

| Rule | Key | Default | Stops |
|---|---|---|---|
| `login-ip` | client IP | 20 / 1 min | one machine trying many accounts |
| `login-email` | account type + SHA-256 of the lower-cased email | 5 / 1 min | many machines trying one account |
| `signup-ip` | client IP | 5 / 1 h | signup spam (each signup sends an email) |
| `signup-email` | account type + email hash | 2 / 1 h | repeated signups for one address |

- **How it works.** `AuthRateLimiter.check(...)` runs at the top of each login/signup method (the email is in the JSON body, so it can't run earlier).
  It takes one token from the IP bucket and one from the email bucket; if either is empty it throws `TooManyRequestsException`, which becomes
  `429` with `Retry-After`. The decision is a single Lua script (`redis/rate-limit.lua`), so it is atomic across threads and instances and uses Redis's clock.
  A bucket holds `capacity` tokens and refills evenly over `window`, so "5 / 1 min" is a burst of 5, then one more every 12 s.
- **Configurable.** `app.rate-limit.enabled` and `app.rate-limit.rules.<name>.{capacity,window}` in `application.yaml` / `application-prod.yaml`.
  Rules you don't set keep the defaults in `RateLimitProperties`. Any rule name works for `RateLimiter.tryAcquire(rule, key)`, so adding a limit elsewhere is one config entry plus one call.
- **IP and email are separate buckets on purpose.** A combined key would let an attacker rotate IPs and get a fresh counter per pair.
- **Fails open.** If Redis is unreachable the request is allowed and a warning is logged (`spring.data.redis.timeout` is 500 ms, so it fails fast). Refresh-token calls still need Redis and will fail while it is down.
- **Client IP.** `request.getRemoteAddr()`. Behind Nginx, prod sets `server.forward-headers-strategy: native`, so the IP comes from `X-Forwarded-For`; Nginx must send that header, and the app must not be reachable except through Nginx or the header can be spoofed.
- **Not covered yet.** Per-user limits (apply, upload, post job), `/auth/refresh`, and the public job search. Nginx limits are a separate layer (nginx keeps its own counters in memory, not in Redis).
- **A lockout side effect.** Someone can burn a victim's `login-email` budget by failing on purpose; the limit is a few minutes, not a permanent lock.

## 7. File upload security

`service/valid/FileValidationService` runs before anything is **written to disk**, in this order:

1. non-empty file; 2. size ≤ `app.upload.resume.max-file-size`; 3. client-declared `Content-Type` is PDF or DOCX;
4. filename has no `..` after `StringUtils.cleanPath`; 5. **Tika sniffs the real bytes** (`tika.detect`)
and the detected type must be PDF/DOCX, which defeats a renamed `.exe` with a PDF content type.

Order caveat: `ResumeService.upload` calls `extractTxt` (a full Tika *parse*) **before** `storePdf`, which is where
validation lives. An unvalidated file is therefore parsed before it is rejected (gap 15).

Storage (`LocalStorageService`) never uses the client's filename for the path: the file is saved as
`<UUID>.<extension>` under `app.upload.resume.root-dir/resumes`. The original name is kept only as
metadata (`Resume.actualName`) and used in `Content-Disposition` on download.

Uploads are `CANDIDATE`-only; downloads are either the owning candidate or (via an application) the
company / hiring manager who manages that job.

## 8. Frontend auth handling

- Token and role live in `localStorage` (`hirely-token`, `hirely-role`) — `Frontend/src/lib/role.tsx`.
- The frontend decodes the JWT payload **without verifying it**, only to read `exp` and `type` for routing and UI.
  This is cosmetic. The backend re-verifies every request, so editing the stored role only changes which pages the UI shows.
- `Frontend/src/lib/api.ts` attaches `Authorization: Bearer …`, and on **401 or 403** clears the token and role and redirects to
  `/signin`. Note that a 403 (for example an ownership check failing) therefore also logs the user out.
- `localStorage` tokens are readable by any XSS payload. The trade-off is chosen for simplicity (no cookies, no CSRF for the API);
  an `HttpOnly` cookie would remove the XSS exposure but would bring CSRF back.

## 9. Known gaps (verified in code)

Ordered roughly by severity. See [`scale.md`](scale.md) for the full audit and fix plan.

| # | Gap | Where |
|---|---|---|
| 1 | ~~**Secrets are committed**~~ **Fixed in code** on `fix/security-hygiene`: secrets live in the gitignored `application.local.yaml`, the tracked yaml has `${ENV_VAR}` placeholders. The old values are still in git history: rotate them (SMTP, DB, JWT secret) | `application.yaml`, `application.local.yaml` |
| 2 | **Any authenticated user can delete any job posting.** `DELETE /api/post-job/{id}` has no account-type or ownership check and falls through to `anyRequest().authenticated()`; the cascade removes its applications | `apis/job/JobApi.deleteJobPosting` |
| 3 | **Expired or malformed token isn't a clean 401.** `extractClaim` runs *outside* the filter's `try`, so `ExpiredJwtException` / `MalformedJwtException` propagate out of the filter (not run-tested; expect an error response rather than the JSON 401) | `security/JwtFilter` |
| 4 | **No revocation, no refresh token**, 24 h lifetime. Logout is client-side only (`todo.txt` item) | `JwtService` |
| 5 | ~~**No rate limiting** on `/login/**` or `/signup/**`~~ **Fixed** on `feature/rate-limiting` (see §6b). Still open: per-user limits, `/auth/refresh`, job search | `security/ratelimit` |
| 6 | ~~**Leftovers are public**~~ **Fixed**: `/migrate-pass`, `TestController` and `TestMain` removed | `SecurityConfig` |
| 7 | **Signup input isn't validated**: signup DTOs have no `@Valid`, so no email-format or password-strength rule. Also, `Company.email` and `HiringManager.email` have **no unique constraint** (only `Candidate.email` does), so duplicates are possible and `findByEmail` returning `Optional` would then throw | `dto/auth/*SignupRequest`, `models/company/*` |
| 8 | **Object-level gap on hiring managers**: `GET /api/hiring-managers/{id}` has no ownership check, so any company or hiring manager can read any manager's record | `apis/company/HiringManagerApi` |
| 9 | `JwtFilter` does one DB lookup per authenticated request, and parses the token three times | `JwtFilter`, `JwtService` |
| 10 | `AuthenticationRequest.password` is annotated with `jakarta.annotation.Nonnull`, which is **not** a validation constraint, so `@Valid` doesn't reject a null password at the controller | `dto/auth/AuthenticationRequest` |
| 11 | ~~Dev profile logs `org.springframework.security` at DEBUG and `show-sql: true`~~ **Fixed**: off by default; opt in from `application.local.yaml` | `application.yaml` |
| 12 | A `dev`-profile in-memory user bean with hard-coded credentials exists in `SecurityBeanConfig`. It only activates if `dev` is set as an active profile, so never enable that profile on a reachable host | `config/SecurityBeanConfig` |
| 13 | Effective upload cap is **5 MB** (`spring.servlet.multipart.max-file-size`), lower than the 10 MB `app.upload.resume.max-file-size` the validator and README advertise | `application*.yaml` |
| 14 | `AppRoles` enum is unused (roles are plain `ROLE_*` strings) | `security/AppRoles` |
| 15 | **Upload is parsed before it is validated.** `ResumeService.upload` runs `tika.parseToString` first and `FileValidationService` second. With `tika-parsers-standard-package` on the classpath, Tika will try to parse any format it recognises, so untrusted input reaches the parsers before the PDF/DOCX allow-list. Validate first, parse second | `service/storage/ResumeService`, `LocalStorageService` |
| 16 | The stored file's extension comes from the client filename (`<UUID>.<client extension>`); content is Tika-checked but the extension is not whitelisted | `service/storage/LocalStorageService` |

## 10. Checklist when adding an endpoint

1. Decide who may call it, and add a URL rule in `SecurityConfig` **above** any broader pattern that would match it first.
2. In the controller, start with `CurrentUser.require(user, ...)`.
3. If it touches an owned resource, scope the query by owner (`findByIdAndOwnerId`) or add an `assertCan…` check in the service.
   Never trust an ID from the path/body as proof of ownership.
4. Return DTOs, never entities (entities carry password hashes).

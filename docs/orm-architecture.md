# ORM Architecture

How Hirely maps its domain to PostgreSQL with Spring Data JPA / Hibernate 6, and the patterns used to read and write it.
Paths are relative to `src/main/java/com/sai/hirely/` unless stated. Everything was checked against the code.

## 1. Layering

```
 apis/ (controllers)  ──►  service/  ──►  repository/  ──►  models/ (JPA entities)  ──►  PostgreSQL
        ▲   │                  │
        │   ▼                  ▼
       dto/ (records)  ◄──  mappers/ (MapStruct)
```

| Layer | Package | Rule |
|---|---|---|
| Controller | `apis/` | HTTP only: auth checks, call a service, return a DTO. No repository access except a couple of lookups (e.g. `JobApi` reads `HiringManagerRepo`) |
| Service | `service/` | Business rules and **transaction boundaries** (`@Transactional`) |
| Repository | `repository/` | Spring Data interfaces + one custom Criteria repo |
| Entity | `models/` | JPA mapping only; lightweight helper methods (`addCandidateSkill`, …) |
| DTO | `dto/` | Java `record`s for requests/responses. Entities are not returned from controllers |
| Mapper | `mappers/` | MapStruct (`componentModel = "spring"`), generated at compile time (no reflection) |

Why DTOs and not entities: `Candidate`, `Company` and `HiringManager` carry password hashes, and entity graphs are
lazy/cyclic. Several entities still have `@JsonIgnore` on collections; that is a leftover safety net, not the design.

## 2. Domain model

```mermaid
erDiagram
    COMPANY ||--o{ DEPARTMENT : has
    DEPARTMENT ||--o{ HIRING_MANAGER : has
    COMPANY }o--|| INDUSTRY : "belongs to"
    COMPANY ||--o{ JOB_POSTING : owns
    HIRING_MANAGER |o--o{ JOB_POSTING : "posted (nullable)"
    ROLE ||--o{ JOB_POSTING : categorises
    JOB_POSTING ||--o{ JOB_SKILL : requires
    SKILL ||--o{ JOB_SKILL : "in"
    JOB_POSTING ||--o{ JOB_APPLICATION : receives
    CANDIDATE ||--o{ JOB_APPLICATION : submits
    RESUME |o--o{ JOB_APPLICATION : "attached to"
    CANDIDATE ||--o{ RESUME : uploads
    CANDIDATE ||--o{ CANDIDATE_SKILL : has
    SKILL ||--o{ CANDIDATE_SKILL : "in"
    CANDIDATE ||--o{ CANDIDATE_EXPERIENCE : has
    ROLE ||--o{ CANDIDATE_EXPERIENCE : "as"
    COMPANY |o--o{ CANDIDATE_EXPERIENCE : "at (nullable)"
    CANDIDATE ||--o{ COMPANY_REVIEW : writes
    COMPANY ||--o{ COMPANY_REVIEW : receives
    CANDIDATE ||--o{ CANDIDATE_INTEREST : "alerts for role (no FK)"
    JOB_APPLICATION ||--o{ JOB_ROUND : "has (not wired up yet)"
```

Points the diagram can't show:

- A company is **not** linked directly to hiring managers; the path is `Company → Department → HiringManager`.
  `JobPosting` has *both* a `company` (always) and a `hiringManager` (null when the company posts directly).
  That is why `JobApi.createJobPosting` resolves the company differently for the two account types.
- `Company` has no `Set<JobPosting>`; the relation is unidirectional from `JobPosting`. Company → jobs goes through `JobPostingRepo`.
- `Location` (`country`, `state`, `city`) is an `@Embeddable` reused by `Candidate`, `Company` and `JobPosting`, so those columns sit
  inline on each table with no join.
- `JobRound` is mapped and seeded, but has no accessors and no API yet.

## 3. Mapping conventions

### Primary keys
- **`GenerationType.SEQUENCE` with `allocationSize = 50`** on every entity, one sequence per entity (`candidate_seq`,
  `job_posting_seq`, …). `Resume` uses the default generator, which Hibernate names `resumes_seq` from the entity name.
- Hibernate fetches a block of 50 IDs per round trip and hands them out in memory. IDs are known **before** the insert, so
  inserts can be **JDBC-batched** (an `IDENTITY` column would disable batching). `seed.sql` depends on these sequence names.

### Composite keys (`@EmbeddedId` + `@MapsId`)
Used for pure join tables that carry extra attributes:

| Entity | Key class | Extra columns |
|---|---|---|
| `CandidateSkill` | `CandidateSkillKey(skillId, candidateId)` | `proficiency` |
| `JobSkillRequirement` | `JobSkillKey(jobPostingId, skillId)` | `proficiency`, `required` |
| `CandidateInterests` | `CandidateInterestsKey(candidateId, roleId)` | none |

`@MapsId("candidateId")` on the `@ManyToOne` makes the FK column *be* the key column, so there's one column, not two.
Key classes must implement `equals`/`hashCode` (they do) because Hibernate uses them in its persistence-context maps.
`CandidateInterests` is deliberately the odd one out: plain `long`s, **no `@ManyToOne` and no foreign keys**. It's a cheap
"alert me for this role" subscription list.

### Other conventions
- **Enums are `@Enumerated(EnumType.STRING)`**: `ApplicationStatus`, `Gender`, `PostingStatus`, `Proficiency`, `JobType`, `WorkMode`.
  Strings survive enum reordering (ordinals don't). `seed.sql` relies on the string form.
- **Uniqueness lives in the schema**: `skills.name`, `roles.name`, `industries.name`, `candidates.email`,
  `job_applications (candidate_id, job_posting_id)`, `job_skills (job_posting_id, skill_id)`.
  `companies.email` and `hiring_managers.email` are **not** unique (a gap, see [`auth-and-security.md`](auth-and-security.md)).
- **Check constraints** (`@Check`): `job_postings.salary_lower <= salary_higher`, `job_rounds.rating BETWEEN 1 AND 10`.
- **Large text** uses `columnDefinition = "TEXT"` (descriptions, review text, resume content).
- **Indexes declared on the entity**:

| Table | Index | Serves |
|---|---|---|
| `job_postings` | `company_id` | a company's jobs |
| `job_postings` | `(role_id, status)` | browse by role + OPEN |
| `job_postings` | `(salary_higher, salary_lower)` | salary filter |
| `job_applications` | `candidate_id` | a candidate's applications |
| `candidate_skills` | `(skill_id, proficiency)` | "who has skill X at level Y" |
| `job_skills` | `(skill_id, proficiency)` | "jobs needing skill X" |
| `company_reviews` | `company_id`, `candidate_id` | reviews by company / author |

  Missing and worth adding: `job_applications.job_posting_id` (Postgres doesn't index FKs automatically, and the unique
  constraint leads with `candidate_id`), and a `status`/`posted_at` index for the default browse query.

### Cascades and orphan removal
| Parent → child | Cascade | `orphanRemoval` |
|---|---|---|
| `Candidate` → `CandidateSkill`, `JobApplication` | ALL | yes |
| `Candidate` → `CandidateExperience`, `Resume` | ALL | no |
| `Company` → `Department` | ALL | yes |
| `Department` → `HiringManager` | ALL | yes |
| `HiringManager` → `JobPosting` | ALL | yes |
| `JobPosting` → `JobSkillRequirement`, `JobApplication` | ALL | yes |

Consequence: deleting a job, or a hiring manager, **cascades through jobs to every application** and loads each row to do it
(Hibernate deletes children one by one). That also erases the candidates' application history.

### Auditing timestamps are set by hand
`@CreatedDate` appears on `JobPosting.postedAt`, `JobApplication.appliedAt` and `CompanyReview.createdAt`, but **no
`@EnableJpaAuditing` exists** and only `CompanyReview` has `@EntityListeners(AuditingEntityListener.class)`. The annotation does nothing today.
The services assign the values manually: `apply()` and `addReview()` use `LocalDateTime.now()`, but
`JobPostingService.getJobPosting` copies `postedAt` **from the request**, so it is client-controlled and can be null. Either enable
auditing (and stop accepting `postedAt` from the client) or drop the annotation.

## 4. Fetching strategy

Defaults in play (JPA spec): `@ManyToOne` is **EAGER**, `@OneToMany` is **LAZY**. Only `JobApplication.resume` is explicitly `LAZY`.
So loading a `JobApplication` eagerly pulls its `Candidate` and `JobPosting`, which in turn pull `Company`, `HiringManager`, `RoleEntity`.

The code works around this by choosing, per use case, how the object graph is loaded:

| Technique | Where | Why |
|---|---|---|
| **JPQL `join fetch`** | `JobPostingRepo.findWholeObjectGraph*`, `JobApplicationRepo.findForCandidate / findForJobWithCandidate / findWithJobById`, `HiringManagerRepo.findWithCompanyById` | Load a whole graph in one statement instead of N lazy hits |
| **Constructor-expression projection** | `CandidateRepo.findAllCandidateSKills` → `CandidateSkillDto` | Select only the columns the DTO needs; no entities, no lazy loading |
| **Derived queries** | `findByEmail`, `findByCandidateIdOrderByUploadedAtDesc`, `findByIdAndCandidateId`, `findByIdRoleId` | Simple lookups |
| **Criteria API + `cb.construct`** | `repository/specifications/jobPosting/JobCriteriaApiRepo` | Dynamic job-search filter returning `JobCard` DTOs directly (see [`system-design-decisions.md`](system-design-decisions.md)) |
| **`getReferenceById`** | `JobPostingService`, `CandidateSkillService` | Build a FK reference (an uninitialised proxy) without a SELECT |
| **`flush()` + `clear()` + re-fetch** | `JobPostingService.createJobPosting` | Save, then reload the full graph so the response mapper sees consistent, fully-initialised data |

`join fetch` of **two** collections in one query would produce a Cartesian product; the code avoids this by fetching one
collection per query (e.g. `skillRequirements` only, `candidateSkills` only) plus `distinct`.

### Open Session In View
`spring.jpa.open-in-view` is **not set**, so Spring Boot's default (`true`) applies: the `EntityManager` (and a DB connection once it's first used) stays
open until the response is written. It's why lazy collections can be touched in mappers and controllers without a
`LazyInitializationException`, and also why N+1 problems don't fail loudly. With a Hikari pool of 10, this ties up connections. Setting it to `false`
is a planned step in [`scale.md`](scale.md).

## 5. Transactions

- `@Transactional` is on the **service** layer. Some services are annotated at class level (`JobApplicationService`, `CompanyReviewService`),
  others per method. Reads use `@Transactional(readOnly = true)`, which lets Hibernate skip dirty-checking.
- **Dirty checking is relied on for updates**: `JobApplicationService.updateStatus` just calls `application.setStatus(...)` on a managed entity; there is no `save()`.
  The same applies to `HiringManagerService.updateHiringManager`. This only works **inside** a transaction. `CandidateSkillService.updateSkill`
  has no `@Transactional` and never calls `save()`, so see the issue in section 8.
- `@Async` email sends run **inside** the caller's transaction window, so an email can go out for a transaction that later rolls back (see [`system-design-decisions.md`](system-design-decisions.md)).
- `ResumeService.upload` keeps a transaction open while Tika parses and the file is written to disk.

## 6. Hibernate / JDBC configuration

From `src/main/resources/application*.yaml`:

| Setting | Value | Effect |
|---|---|---|
| `ddl-auto` | `update` (dev and prod) | Hibernate creates/alters tables at startup. **No migration tool**, no rollback; it never drops or fixes columns |
| `hibernate.jdbc.batch_size` | 25 | Group up to 25 inserts/updates per round trip |
| `hibernate.order_inserts` / `order_updates` | true | Sort statements by entity so batching actually kicks in |
| JDBC URL `reWriteBatchedInserts=true` | dev URL only | PostgreSQL driver rewrites a batch into multi-row `INSERT`. The prod URL comes from an env var and must include it to get the same benefit |
| Hikari | max 10, min idle 5, 30 s connection timeout | Pool is small relative to Tomcat's default 200 threads |
| `show-sql` / `format_sql` | true in dev, false in prod | Dev only; skews load tests |

## 7. Writing data: patterns worth knowing

- **Idempotent-ish "add skills"**: `CandidateSkillService.addSkills` checks `existsById(key)` and skips duplicates, then `saveAll`. The composite PK is the backstop.
- **"Create or reuse" for roles**: `JobPostingService.getJobPosting` does `findByName`, then `save` if absent. That is check-then-insert, so two concurrent
  requests can both miss and one hits the unique constraint. The constraint prevents duplicates but the loser gets an error, not a graceful reuse.
- **"Create or reuse" for skills**: `SkillService.createSkills` goes the other way: `save()` inside a `try`, and on `DataIntegrityViolationException` falls back to `findByName`.
  The intent is right (let the unique constraint decide), but it likely doesn't work as written (not run-tested): with sequence IDs, `save()` only queues the
  insert until flush, so the violation surfaces at commit, outside the `try`; and in PostgreSQL a failed statement aborts the whole transaction, so the fallback query couldn't run in it anyway.
  The robust form is `INSERT ... ON CONFLICT (name) DO NOTHING` followed by a select.
- **Back-references through helper methods** (`candidate.addCandidateSkill(cs)`) keep both sides of a bidirectional relation in sync.
- **Applying twice** is stopped only by the unique `(candidate_id, job_posting_id)` constraint, which surfaces as a constraint violation rather than a handled "already applied".
- **No optimistic locking**: there is no `@Version` anywhere, so two hiring managers updating the same application's status is last-write-wins.

## 8. Known ORM-level issues (verified)

| Issue | Where |
|---|---|
| **`updateSkill` probably never saves.** `CandidateSkillService.updateSkill` has no `@Transactional` and no `save()`. `findById` runs in its own short transaction, and the later `setProficiency` happens on a managed entity with no transaction to flush it, so the `PATCH /api/candidate-skills/...` likely returns success without changing the row. Not run-tested; add `@Transactional` | `service/candidate/CandidateSkillService.updateSkill` |
| `findApplicants` fetches candidate skills but **not** experiences. `candidate.getCandidateExperiences()` is lazy, and each experience's `role` / `company` are EAGER, so every applicant adds a query for experiences plus further queries per experience (classic N+1; the count scales with applicants and their experiences) | `JobApplicationService.findApplicants` |
| `apply()` calls `candidate.getResumes()` to find one resume by id, which loads **every** resume row including the full extracted `content` TEXT | `JobApplicationService.apply` |
| Job search runs **two** queries (page + `countDistinct`) with the same joins; `LIKE '%x%'` on `lower(...)` can't use a B-tree index; offset pagination; default sort is `postedAt ASC` (oldest first) with no tiebreaker | `JobCriteriaApiRepo` |
| Skill filter uses `IN` on the join, so a job matches if it has **any** of the requested skills, not all | `JobCriteriaApiRepo.buildPredicates` |
| When `title` is set, a second `company` join is added on top of the existing inner join | `JobCriteriaApiRepo.buildPredicates` |
| `JobSpecification` is **dead code** and wouldn't work if used: it references attributes that don't exist (`salaryGreater`, `jobSkills`). `JobPostingRepo` still extends `JpaSpecificationExecutor` | `repository/specifications/jobPosting/JobSpecification` |
| `Resume.content` (full extracted text) lives in the `resumes` row and is loaded with the entity | `models/utils/Resume` |
| Deleting a resume deletes the row but not the file on disk | `ResumeService.delete` |
| `JobPosting.postedAt` is client-supplied (see section 3) | `JobPostingService.getJobPosting` |
| `ddl-auto: update` in prod | `application-prod.yaml` |

## 9. Checklist: adding an entity

1. Entity in `models/<area>/`, `@Table(name=..., indexes=..., uniqueConstraints=...)`; declare **every FK you will query by** as an index.
2. `@GeneratedValue(SEQUENCE)` with a named `@SequenceGenerator(allocationSize = 50)`, matching the project convention.
3. Enums as `EnumType.STRING`. Explicit `fetch = LAZY` on `@ManyToOne` unless you need it eager.
4. Repository in `repository/<area>/`. Prefer a `join fetch` / DTO projection for any read that spans relations.
5. DTO records in `dto/<area>/` and a MapStruct mapper in `mappers/`.
6. Service method with `@Transactional` (or `readOnly = true`); put ownership checks here.
7. If seed data is affected, update `scripts/seed.sql` (it hard-codes the sequence names) and re-run `scripts/seed-db.sh`.

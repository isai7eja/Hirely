# Hirely docs

| Doc | Read it when you want to know... |
|---|---|
| [`system-design-decisions.md`](system-design-decisions.md) | **Why** things are built the way they are: 14 design decisions with trade-offs. Start here |
| [`auth-and-security.md`](auth-and-security.md) | How login, JWT, roles, ownership checks, CORS and upload validation work, plus the verified security gaps |
| [`orm-architecture.md`](orm-architecture.md) | Entity model, key/ID strategy, fetch strategy, transactions, Hibernate config, ORM-level issues |
| [`scale.md`](scale.md) | The audit-first scaling plan: findings (S/D/C/A ids) and a phased fix order |
| [`../README.md`](../README.md) | Project overview, API list, deployment (Vercel + EC2 + Nginx + systemd), env vars |
| [`../CLAUDE.md`](../CLAUDE.md) | Working notes for Claude Code: commands, conventions, gotchas |

## Conventions used in these docs

- File paths are relative to `src/main/java/com/sai/hirely/` unless they start with `Frontend/`, `docs/`, `scripts/` or `src/main/resources/`.
- Statements were checked against the code. Anything that was reasoned about but not run is marked *(unverified)* or "not run-tested".
- `scale.md` was written separately; where it and the code disagree, the code wins. Update the doc.

## Seeding the database

```bash
scripts/seed-db.sh              # container "hirely_db", db "hirely", user "user"; asks before wiping
scripts/seed-db.sh -h           # all options
```

The Spring Boot app must have started once against the database first (Hibernate creates the tables).
`seed.sql` **truncates all tables** before loading. Seeded accounts have placeholder password hashes and cannot log in.

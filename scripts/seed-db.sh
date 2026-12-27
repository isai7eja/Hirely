#!/usr/bin/env bash
#
# Seed the Hirely PostgreSQL database that runs inside a Docker container.
#
# Loads seed.sql (next to this script) through `docker exec ... psql`, so no local psql install is needed.
#
# WARNING: seed.sql TRUNCATEs every application table (RESTART IDENTITY CASCADE) before
# inserting. Anything already in the target database is lost. The script asks first.
#
# Defaults match src/main/resources/application.yaml (dev profile). Override with flags or env.
#
#   Flag  Env var               Default
#   -c    HIRELY_DB_CONTAINER   hirely_db
#   -d    HIRELY_DB_NAME        hirely
#   -U    HIRELY_DB_USER        user
#   -f    HIRELY_SEED_FILE      <repo>/scripts/seed.sql
#   -y    (skip confirmation)
#
# Examples:
#   scripts/seed-db.sh                          # container hirely_db, asks before wiping
#   scripts/seed-db.sh -y                       # no prompt (CI / repeat runs)
#   scripts/seed-db.sh -c my_pg -d hirely_db -U hirely_user

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

CONTAINER="${HIRELY_DB_CONTAINER:-hirely_db}"
DB_NAME="${HIRELY_DB_NAME:-hirely}"
DB_USER="${HIRELY_DB_USER:-user}"
SEED_FILE="${HIRELY_SEED_FILE:-${SCRIPT_DIR}/seed.sql}"
ASSUME_YES=0

usage() {
  sed -n "3,23p" "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'
}

die() {
  echo "error: $*" >&2
  exit 1
}

while getopts "c:d:U:f:yh" opt; do
  case "${opt}" in
    c) CONTAINER="${OPTARG}" ;;
    d) DB_NAME="${OPTARG}" ;;
    U) DB_USER="${OPTARG}" ;;
    f) SEED_FILE="${OPTARG}" ;;
    y) ASSUME_YES=1 ;;
    h) usage; exit 0 ;;
    *) usage >&2; exit 2 ;;
  esac
done

command -v docker >/dev/null 2>&1 || die "docker is not installed or not on PATH."
[ -f "${SEED_FILE}" ] || die "seed file not found: ${SEED_FILE}"

# Exact-name match: `docker ps --filter name=` is a substring/regex match, so anchor it.
if ! docker ps -a --format '{{.Names}}' | grep -Fxq "${CONTAINER}"; then
  die "container '${CONTAINER}' does not exist. Create it, or pass -c <name> (see: docker ps -a)."
fi
if [ "$(docker inspect -f '{{.State.Running}}' "${CONTAINER}")" != "true" ]; then
  die "container '${CONTAINER}' is not running. Start it with: docker start ${CONTAINER}"
fi

PSQL=(docker exec -i "${CONTAINER}" psql -U "${DB_USER}" -d "${DB_NAME}" -v ON_ERROR_STOP=1 -X -q)

if ! docker exec "${CONTAINER}" pg_isready -U "${DB_USER}" -d "${DB_NAME}" >/dev/null 2>&1; then
  die "postgres in '${CONTAINER}' is not accepting connections for database '${DB_NAME}' as '${DB_USER}'."
fi

# The schema is created by Hibernate (ddl-auto: update) when the app first starts.
# Without it every INSERT in seed.sql fails, and the TRUNCATE at the top would fail too.
missing="$("${PSQL[@]}" -tA -c "
  SELECT string_agg(t, ', ')
  FROM unnest(ARRAY['industries','roles','skills','companies','hiring_departments',
                    'hiring_managers','candidates','candidate_skills','candidate_experiences',
                    'resumes','job_postings','job_skills','job_applications','job_rounds',
                    'company_reviews']) AS t
  WHERE to_regclass('public.' || t) IS NULL;" </dev/null)"
if [ -n "${missing}" ]; then
  die "tables missing in '${DB_NAME}': ${missing}
       Start the Spring Boot app once against this database so Hibernate creates the schema, then re-run."
fi

if [ "${ASSUME_YES}" -ne 1 ]; then
  echo "This will TRUNCATE all Hirely tables in database '${DB_NAME}' (container '${CONTAINER}')"
  echo "and load ${SEED_FILE}."
  printf "Type the database name to continue: "
  read -r answer || die "aborted (no input)."
  [ "${answer}" = "${DB_NAME}" ] || die "aborted."
fi

echo "Seeding '${DB_NAME}' in container '${CONTAINER}' from ${SEED_FILE} ..."
# -q hides notices; the final SELECT in seed.sql prints the per-table row counts.
"${PSQL[@]}" < "${SEED_FILE}"
echo "Done."

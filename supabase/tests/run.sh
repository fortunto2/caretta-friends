#!/bin/bash
# Applies the migrations to a throwaway local Postgres and tests who can read private nests, and what a
# deleted account leaves behind.
# Never talks to Supabase. Needs a Postgres server that has PostGIS and moddatetime:
#   brew install postgresql@18 postgis && supabase/tests/run.sh      (or PG_BIN=<dir with initdb>)
# The same checks also run without the migration they are about and must fail there, so a green run proves
# they can go red.
set -euo pipefail
cd "$(dirname "$0")/.."

# Homebrew's current PostGIS is built for 17 and 18 only.
if [ -z "${PG_BIN:-}" ]; then
    for v in 18 17; do
        d=$(brew --prefix)/opt/postgresql@$v/bin
        [ -x "$d/initdb" ] && PG_BIN=$d && break
    done
fi
[ -x "${PG_BIN:-}/initdb" ] || { echo "no Postgres 17 or 18 found, set PG_BIN" >&2; exit 2; }

# A short path: a unix socket path is limited to 103 characters.
tmp=$(mktemp -d /tmp/caretta-rls.XXXXXX)
cleanup() {
    "$PG_BIN/pg_ctl" -D "$tmp/data" -m immediate stop >/dev/null 2>&1 || true
    if command -v trash >/dev/null; then trash "$tmp"; else rm -rf "$tmp"; fi
}
trap cleanup EXIT

unset PGHOST PGHOSTADDR PGPORT PGUSER PGDATABASE PGPASSWORD PGSERVICE PGOPTIONS
export LC_ALL=C
"$PG_BIN/initdb" -D "$tmp/data" -U postgres -A trust -E UTF8 --no-sync >"$tmp/initdb.log"
"$PG_BIN/pg_ctl" -D "$tmp/data" -l "$tmp/server.log" -t 300 -w \
    -o "-c listen_addresses='' -c unix_socket_directories='$tmp' -c fsync=off -c wal_level=logical" start >/dev/null \
    || { cat "$tmp/server.log" >&2; exit 2; }

sql() { PGOPTIONS='-c client_min_messages=warning' "$PG_BIN/psql" -X -q -h "$tmp" -U postgres -v ON_ERROR_STOP=1 "$@"; }

# Nothing is created or changed until the server is proven to be the one started above.
at=$(sql -d postgres -At -c 'show data_directory')
[ "$(cd "$at" 2>/dev/null && pwd -P)" = "$(cd "$tmp/data" && pwd -P)" ] || { echo "connected to another server: $at" >&2; exit 2; }

# "before" stops ahead of 0011; "after" is a copy of it with the rest applied, twice to prove 0011 re-runs.
sql -d postgres -c 'create database before'
sql -d before -f tests/supabase_stub.sql
for f in migrations/*.sql; do if [[ $(basename "$f") < 0011_ ]]; then sql -d before -f "$f"; fi; done
# A private row from before 0011, with the statistics autovacuum would have collected on it.
for t in nests markers; do
    sql -d before -c "insert into $t (id, lat, lng, payload) values ('early', 12, 20, '{\"visibility\":\"PRIVATE\"}')" \
        -c "analyze $t"
done
sql -d postgres -c 'create database after template before'
# On Supabase the migrations run as an owner who is not a superuser, so the first run here does too.
sql -d after -c 'create role hosted_owner; grant all on schema public to hosted_owner; grant usage on schema auth to hosted_owner' \
    -c 'alter table nests owner to hosted_owner; alter table markers owner to hosted_owner; alter view beach_nest_stats owner to hosted_owner' \
    -c 'alter table patrols owner to hosted_owner; alter table profiles owner to hosted_owner; grant select, delete on auth.users to hosted_owner' \
    -c 'alter function delete_account() owner to hosted_owner'
# "named" stops ahead of 0012, with what an account deleted back then left behind; "nameless" gets 0012.
sql -d after -c 'set role hosted_owner' -f migrations/0011_private_nest_reads.sql
sql -d postgres -c 'create database named template after'
sql -d named -f tests/deleted_before_0012.sql
sql -d postgres -c 'create database nameless template named'
sql -d nameless -c 'set role hosted_owner' -f migrations/0012_anonymous_after_deletion.sql
sql -d nameless -f migrations/0012_anonymous_after_deletion.sql
for f in migrations/*.sql; do if [[ $(basename "$f") > 0011_ ]]; then sql -d after -c 'set role hosted_owner' -f "$f"; fi; done
sql -d after -f migrations/0011_private_nest_reads.sql

echo "== without 0011: the checks must fail"
if sql -d before -f tests/private_reads_test.sql >"$tmp/before.log" 2>&1; then
    cat "$tmp/before.log"; echo "the test passes without the migration, so it proves nothing" >&2; exit 1
fi
# Only failed checks count as red, not a broken script.
grep -q 'checks failed' "$tmp/before.log" || { cat "$tmp/before.log" >&2; exit 1; }
grep -E '^FAIL|checks failed' "$tmp/before.log"
# Every PostGIS helper must have answered there, or its silence after 0011 proves nothing.
for t in nests markers; do for h in _postgis_index_extent _postgis_stats st_estimatedextent; do
    grep -q "^FAIL $t: $h tells anon nothing" "$tmp/before.log" || { echo "$h gave no extent of $t without 0011" >&2; exit 1; }
done; done
# So must the row estimates.
for c in nests.lat nests.lng nests.code nests.created_by markers.lat markers.lng markers.note; do
    grep -q "^FAIL $c: row estimates" "$tmp/before.log" || { echo "row estimates did not give away $c without 0011" >&2; exit 1; }
done

echo "== with every migration: the checks must pass"
sql -d after -f tests/private_reads_test.sql

echo "== 0011 gives up instead of queueing behind a long read"
sql -d after -c 'begin; select count(*) from nests; select pg_sleep(20);' >/dev/null 2>&1 &
reader=$!
for _ in $(seq 50); do
    asleep=$(sql -d after -At -c "select count(*) from pg_stat_activity where query like '%pg_sleep(20)%' and wait_event = 'PgSleep'" || true)
    [ "$asleep" = 1 ] && break
    kill -0 "$reader" 2>/dev/null || break
    sleep 0.1
done
[ "$asleep" = 1 ] || { echo "the long read never started" >&2; exit 1; }
if sql -d after -f migrations/0011_private_nest_reads.sql >"$tmp/locked.log" 2>&1; then echo "0011 did not meet the lock" >&2; exit 1; fi
kill -0 "$reader" 2>/dev/null || { echo "0011 waited for the reader to finish" >&2; exit 1; }
grep -q 'lock timeout' "$tmp/locked.log" || { cat "$tmp/locked.log" >&2; exit 1; }

echo "== without 0012: the deletion checks must fail"
if sql -d named -f tests/account_deletion_test.sql >"$tmp/named.log" 2>&1; then
    cat "$tmp/named.log"; echo "the test passes without the migration, so it proves nothing" >&2; exit 1
fi
grep -q 'checks failed' "$tmp/named.log" || { cat "$tmp/named.log" >&2; exit 1; }
grep -E '^FAIL|checks failed' "$tmp/named.log"

echo "== with 0012: the deletion checks must pass"
sql -d nameless -f tests/account_deletion_test.sql
echo PASS

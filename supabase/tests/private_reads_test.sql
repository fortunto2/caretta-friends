-- Who can read a PRIVATE nest or marker (migration 0011). Synthetic rows only.
-- Every check is recorded, then the script fails if any of them did.
\o /dev/null

create schema t;
grant usage on schema t to public;
create table t.result (n serial, ok boolean, name text);
grant insert, select on t.result to public;
grant usage on sequence t.result_n_seq to public;

create function t.ok(name text, ok boolean) returns void language sql as
    $$ insert into t.result (name, ok) values (name, coalesce(ok, false)) $$;

-- Act as a signed-in volunteer. Anonymous sign-ins have the same role.
create function t.login(uid uuid) returns void language plpgsql as $$
begin
    perform set_config('request.jwt.claims', json_build_object('sub', uid)::text, false);
    set role authenticated;
end $$;

-- The statement PostgREST runs for the client's upsert (resolution=merge-duplicates, return=minimal).
-- Returns the SQLSTATE, '00000' when it went through. `owner` is what the client sends as owner_id.
create function t.push(tbl text, row_id text, owner uuid, payload jsonb, lat float8 default 10, note text default '')
returns text language plpgsql as $$
declare
    body jsonb := jsonb_build_object('id', row_id, 'owner_id', owner, 'lat', lat, 'lng', 20, 'payload', payload)
        || case tbl when 'nests' then jsonb_build_object('beach_id', 'selinus', 'code', note)
                    else jsonb_build_object('type', 'VIOLATION', 'note', note) end;
    cols text := (select string_agg(k, ', ') from jsonb_object_keys(body) k);
begin
    execute format(
        'with src as (insert into %1$I (%2$s) select %2$s from jsonb_populate_record(null::%1$I, $1)
            on conflict (id) do update set %3$s returning 1) select count(*) from src',
        tbl, cols, (select string_agg(format('%1$s = excluded.%1$s', k), ', ') from jsonb_object_keys(body) k)
    ) using body;
    return '00000';
exception when others then
    return sqlstate;
end $$;

-- What the client's own queries return: selectLive() and pullDeletedIds().
create function t.live(tbl text) returns text[] language plpgsql as $$
declare ids text[];
begin
    execute format('select coalesce(array_agg(id order by id), ''{}'') from %I where deleted_at is null', tbl) into ids;
    return ids;
end $$;
create function t.gone(tbl text) returns text[] language plpgsql as $$
declare ids text[];
begin
    execute format('select coalesce(array_agg(id order by id), ''{}'') from %I where deleted_at is not null', tbl) into ids;
    return ids;
end $$;

-- What one of PostGIS's own helpers tells about a table's coordinates; null when it knows nothing.
-- Only "there are no statistics" counts as knowing nothing, any other error stops the script.
create function t.extent(helper text, tbl text) returns text language plpgsql as $$
declare found text;
begin
    execute format(case helper when 'st_estimatedextent' then 'select %s(''public'', %L, ''geog'')'
                                                         else 'select %s(%L, ''geog'')' end, helper, tbl) into found;
    return found;
exception when internal_error then
    if sqlerrm not like 'stats for "%" do not exist' then raise; end if;
    return null;
end $$;

-- How many rows the planner expects, which PostgREST also tells anyone who asks for count=planned.
create function t.planned(tbl text, condition text) returns numeric language plpgsql as $$
declare plan json;
begin
    execute format('explain (format json) select id from %I where %s', tbl, condition) into plan;
    return (plan -> 0 -> 'Plan' ->> 'Plan Rows')::numeric;
end $$;

-- The columns that say where a record is, who made it, or what its finder wrote about it.
create view t.secret_column as
    select tbl, col from unnest(array['nests', 'markers']) tbl, unnest(array['geog', 'lat', 'lng']) col
    union all values ('nests', 'code'), ('nests', 'created_by'), ('markers', 'note');
create function t.has_statistics(tbl text, col text) returns boolean language sql as $$
    select exists (select from pg_statistic s join pg_attribute a on a.attrelid = s.starelid and a.attnum = s.staattnum
                   where s.starelid = tbl::regclass and a.attname = col)
$$;

\set finder  '''00000000-0000-0000-0000-00000000000a'''
\set other   '''00000000-0000-0000-0000-00000000000b'''
\set leaving '''00000000-0000-0000-0000-00000000000c'''
insert into auth.users values (:finder), (:other), (:leaving);

-- ── the finder records ─────────────────────────────────────────────────────────────────────────
select t.login(:finder);
select t.ok(tbl || ': owner can insert a private row', t.push(tbl, 'private', :finder, '{"visibility":"PRIVATE"}') = '00000'),
       t.ok(tbl || ': owner can insert a public row',  t.push(tbl, 'public', :finder, '{"visibility":"PUBLIC"}') = '00000'),
       t.ok(tbl || ': owner can insert a row from before the field', t.push(tbl, 'no-key', :finder, '{}') = '00000'),
       t.ok(tbl || ': owner can insert an unknown visibility', t.push(tbl, 'unknown', :finder, '{"visibility":"TEAM"}') = '00000'),
       t.ok(tbl || ': owner can insert a null visibility', t.push(tbl, 'null-key', :finder, '{"visibility":null}') = '00000'),
       t.ok(tbl || ': owner can insert a private row to retire', t.push(tbl, 'gone-private', :finder, '{"visibility":"PRIVATE"}') = '00000'),
       t.ok(tbl || ': owner can insert a public row to retire',  t.push(tbl, 'gone-public', :finder, '{"visibility":"PUBLIC"}') = '00000')
from unnest(array['nests', 'markers']) tbl;

-- Re-push on every launch, and soft delete.
select t.ok(tbl || ': owner can re-push a private row', t.push(tbl, 'private', :finder, '{"visibility":"PRIVATE"}', 11) = '00000')
from unnest(array['nests', 'markers']) tbl;
update nests   set deleted_at = now() where id like 'gone-%';
update markers set deleted_at = now() where id like 'gone-%';
select t.ok('nests: the re-push reached the row',   (select lat = 11 and geog is not null from nests where id = 'private'));
select t.ok('markers: the re-push reached the row', (select lat = 11 and geog is not null from markers where id = 'private'));
select t.ok(tbl || ': owner reads all own live rows', t.live(tbl) = '{no-key,null-key,private,public,unknown}'),
       t.ok(tbl || ': owner soft-deleted own rows and reads both tombstones', t.gone(tbl) = '{gone-private,gone-public}')
from unnest(array['nests', 'markers']) tbl;
select t.ok('nests_near: owner finds the private nest',     exists (select from nests_near(11, 20) where id = 'private'));
select t.ok('markers_near: owner finds the private marker', exists (select from markers_near(11, 20) where id = 'private'));
reset role;

-- ── a third volunteer records, then deletes the account ────────────────────────────────────────
select t.login(:leaving);
select t.ok(tbl || ': a volunteer about to leave can record',
            t.push(tbl, 'left-private', :leaving, '{"visibility":"PRIVATE"}') = '00000'
        and t.push(tbl, 'left-public',  :leaving, '{"visibility":"PUBLIC"}') = '00000')
from unnest(array['nests', 'markers']) tbl;
select delete_account();
reset role;
select t.ok('account deletion detached the rows', (select count(*) = 2 from nests where id like 'left-%' and owner_id is null));
-- markers.payload is nullable.
insert into markers (id, lat, lng) values ('null-payload', 10, 20);

-- ── any other signed-in account ────────────────────────────────────────────────────────────────
select t.login(:other);
select t.ok('nests: another volunteer reads exactly the public rows',   t.live('nests') = '{left-public,no-key,public}');
select t.ok('markers: another volunteer reads exactly the public rows', t.live('markers') = '{left-public,no-key,null-payload,public}');
select t.ok(tbl || ': another volunteer learns of public deletions only', t.gone(tbl) = '{gone-public}')
from unnest(array['nests', 'markers']) tbl;
select t.ok('nests_near: private nests are not found',     (select array_agg(id order by id) = '{left-public,no-key,public}' from nests_near(10, 20, 1000000)));
select t.ok('markers_near: private markers are not found', (select array_agg(id order by id) = '{left-public,no-key,null-payload,public}' from markers_near(10, 20, 1000000)));
select t.ok('beach_nest_stats: private nests are not counted', (select nests_total = 3 from beach_nest_stats where beach_id = 'selinus'));
select t.ok(tbl || ': another volunteer cannot overwrite a private row', t.push(tbl, 'private', :other, '{"visibility":"PUBLIC"}') = '42501')
from unnest(array['nests', 'markers']) tbl;
reset role;

-- ── no session, and the admin ──────────────────────────────────────────────────────────────────
select set_config('request.jwt.claims', '', false);
set role anon;
select t.ok(tbl || ': the bare anon key reads nothing', t.live(tbl) = '{}' and t.gone(tbl) = '{}')
from unnest(array['nests', 'markers']) tbl;
select t.ok('beach_nest_stats: the bare anon key reads nothing', not exists (select from beach_nest_stats));
select t.ok(tbl || ': ' || helper || ' tells anon nothing from old statistics or an index', t.extent(helper, tbl) is null)
from unnest(array['nests', 'markers']) tbl, unnest(array['_postgis_index_extent', '_postgis_stats', 'st_estimatedextent']) helper;
reset role;
select t.ok(tbl || '.' || col || ': the statistics from before 0011 are gone', not t.has_statistics(tbl, col)) from t.secret_column;

-- One private record far from a thousand public ones, then ANALYZE as autovacuum would.
insert into nests (id, owner_id, lat, lng, code, created_by, payload)
    select 'spread-' || g, :finder::uuid, 10 + g * 0.001, 18 + g * 0.001, 'a' || g, 'a' || g, '{"visibility":"PUBLIC"}'::jsonb
        from generate_series(1, 999) g
    union all select 'spread-secret', :finder::uuid, 12.5, 22.5, 'm', 'm', '{"visibility":"PRIVATE"}'::jsonb;
insert into markers (id, owner_id, lat, lng, note, payload)
    select id, owner_id, lat, lng, code, payload from nests where id like 'spread-%';
analyze nests;
analyze markers;
select t.ok(tbl || '.' || col || ': ANALYZE collects no statistics', not t.has_statistics(tbl, col)) from t.secret_column;
select t.login(:other);
-- Nothing this volunteer can read lies between the two bounds, so the estimate must not change either.
select t.ok(tbl || '.' || col || ': row estimates do not give away a private value',
            t.planned(tbl, format('%I < %L', col, below)) = t.planned(tbl, format('%I < %L', col, above)))
from (values ('nests', 'lat', '11.1', '13'), ('nests', 'lng', '20.1', '23'),
             ('nests', 'code', 'b', 'n'), ('nests', 'created_by', 'b', 'n'),
             ('markers', 'lat', '11.1', '13'), ('markers', 'lng', '20.1', '23'), ('markers', 'note', 'b', 'n')) v (tbl, col, below, above);
reset role;
set role anon;
select t.ok(tbl || ': ' || helper || ' tells anon nothing after ANALYZE', t.extent(helper, tbl) is null)
from unnest(array['nests', 'markers']) tbl, unnest(array['_postgis_index_extent', '_postgis_stats', 'st_estimatedextent']) helper;
reset role;
delete from nests   where id like 'spread-%';
delete from markers where id like 'spread-%';
set role service_role;
select t.ok('nests: the admin reads everything',   (select count(*) = 10 from nests));
select t.ok('markers: the admin reads everything', (select count(*) = 11 from markers));
select t.ok('beach_nest_stats: the admin gets full totals', (select nests_total = 7 from beach_nest_stats where beach_id = 'selinus'));
reset role;

\o
\pset format unaligned
\pset tuples_only on
select case when ok then 'ok   ' else 'FAIL ' end || name from t.result order by n;
do $$
declare failed int := (select count(*) from t.result where not ok);
begin
    if failed > 0 then raise exception '% of % checks failed', failed, (select count(*) from t.result); end if;
end $$;

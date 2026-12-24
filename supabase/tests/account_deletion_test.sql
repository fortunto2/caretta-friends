-- What is left of a volunteer after delete_account() (migration 0012). Synthetic rows only.
-- Every check is recorded, then the script fails if any of them did.
\o /dev/null

create schema t;
grant usage on schema t to public;
create table t.result (n serial, ok boolean, name text);
create function t.ok(name text, ok boolean) returns void language sql as
    $$ insert into t.result (name, ok) values (name, coalesce(ok, false)) $$;

\set leaving '''00000000-0000-0000-0000-00000000000c'''
\set other   '''00000000-0000-0000-0000-00000000000b'''
insert into auth.users values (:leaving), (:other);
insert into profiles (id, display_name) values (:leaving, 'New Name'), (:other, 'Other');

-- What the app writes, from a volunteer who changed their name once. The first entry of the timeline is from
-- before the app stamped a uid, the third is about a dig whose form filled the team in.
create function t.nest(uid uuid, name text, team text) returns jsonb language sql as $$
    select jsonb_build_object('code', 'T-1', 'visibility', 'PUBLIC', 'point', '{"lat": 10, "lng": 20}'::jsonb,
        'foundBy', name, 'foundByUserId', uid, 'excavation', jsonb_build_object('shells', 9, 'team', team),
        'photos', jsonb_build_array(jsonb_build_object('id', 'p1', 'remotePath', uid || '/n/p1.jpg')),
        'updates', jsonb_build_array(
            jsonb_build_object('id', 'u1', 'kind', 'FOUND', 'author', name),
            jsonb_build_object('id', 'u2', 'kind', 'COMMENT', 'author', name, 'authorUserId', uid, 'body', 'second'),
            jsonb_build_object('id', 'u3', 'kind', 'EXCAVATED', 'author', 'New (Name', 'authorUserId', uid)))
$$;
create table t.before as select t.nest(:leaving, 'Ann', 'ann, New (Name & Anna, Joann, Other') as payload;

select set_config('request.jwt.claims', json_build_object('sub', :leaving)::text, false);
grant usage on schema t to authenticated;
grant select on t.before to authenticated;
set role authenticated;
insert into nests (id, owner_id, lat, lng, beach_id, created_by, payload)
    select id, :leaving, 10, 20, 'selinus', 'Ann', payload from t.before, unnest(array['mine', 'handed-over', 'retired']) id;
insert into nests (id, owner_id, lat, lng, created_by, payload) values ('odd', :leaving, 10, 20, 'Ann', '{"updates": [1, "x"]}');
insert into markers (id, owner_id, lat, lng, note, payload) values
    ('mine', :leaving, 10, 20, 'tent', '{"createdBy": "Ann", "note": "tent"}'), ('odd', :leaving, 10, 20, '', null);
insert into patrols (id, owner_id, distance_m, by_name, payload) values
    ('mine', :leaving, 500, 'Ann', '{"by": "Ann", "distanceMeters": 500}');
reset role;
-- An admin gives one nest to another volunteer, who had already noted something on it, and retires one.
update nests set owner_id = :other, payload = jsonb_set(payload, '{updates,0}',
    jsonb_build_object('id', 'u1', 'author', 'Other', 'authorUserId', :other)) where id = 'handed-over';
update nests set deleted_at = now() where id = 'retired';
insert into nests (id, owner_id, lat, lng, created_by, payload)
    values ('not-mine', :other, 10, 20, 'Other', t.nest(:other, 'Other', 'Other'));
insert into patrols (id, owner_id, by_name, payload) values ('not-mine', :other, 'Other', '{"by": "Other"}');

set role authenticated;
select delete_account();
reset role;

-- ── the person is gone ─────────────────────────────────────────────────────────────────────────
select t.ok('the account and the profile are gone',
    not exists (select from auth.users where id = :leaving) and not exists (select from profiles where id = :leaving));
-- Everything a row says, except the photo's address, which 0012 leaves as it is.
create view t.says as
    select 'nests' tbl, id, (to_jsonb(n) #- '{payload,photos}')::text said from nests n
    union all select 'markers', id, to_jsonb(m)::text from markers m
    union all select 'patrols', id, to_jsonb(p)::text from patrols p;
select t.ok(tbl || '.' || id || ': no uid is left', strpos(said, :leaving) = 0),
       t.ok(tbl || '.' || id || ': no name is left', said !~* '\mann\M' and strpos(said, 'New (Name') = 0)
from t.says where id in ('mine', 'retired', 'handed-over', 'odd');
select t.ok('nests.' || id || ': nobody owns it', owner_id is null) from nests where id in ('mine', 'retired', 'odd');
select t.ok('the finder is nobody, not missing', payload ->> 'foundBy' = 'anonymous' and payload ? 'foundByUserId'
    and payload ->> 'foundByUserId' is null and created_by = 'anonymous') from nests where id = 'mine';
select t.ok('others in the excavation team stay, whole words only',
    payload #>> '{excavation,team}' = 'anonymous, anonymous & Anna, Joann, Other') from nests where id = 'mine';
select t.ok('the patrol is by nobody', by_name = 'anonymous' and payload ->> 'by' = 'anonymous') from patrols where id = 'mine';

-- ── the observation is not ─────────────────────────────────────────────────────────────────────
select t.ok('nothing else in the nest changed',
    (select jsonb_agg(u - 'author' - 'authorUserId' order by n) from jsonb_array_elements(n.payload -> 'updates') with ordinality x(u, n))
      = (select jsonb_agg(u - 'author' - 'authorUserId' order by n) from jsonb_array_elements(b.payload -> 'updates') with ordinality x(u, n))
    and n.payload - '{foundBy,foundByUserId,updates,excavation}'::text[] = b.payload - '{foundBy,foundByUserId,updates,excavation}'::text[]
    and n.payload #> '{excavation,shells}' = '9' and n.lat = 10 and n.geog is not null)
from nests n, t.before b where n.id = 'mine';
select t.ok('the marker and the patrol keep what was seen',
    (select payload ->> 'note' = 'tent' from markers where id = 'mine') and (select payload ->> 'distanceMeters' = '500' from patrols where id = 'mine'));
select t.ok('a nest handed over keeps its new owner and their entry',
    owner_id = :other and payload #> '{updates,0}' = jsonb_build_object('id', 'u1', 'author', 'Other', 'authorUserId', :other))
from nests where id = 'handed-over';
select t.ok('other volunteers keep their names',
    (select payload = t.nest(:other, 'Other', 'Other') and created_by = 'Other' and owner_id = :other from nests where id = 'not-mine')
    and (select by_name = 'Other' and payload ->> 'by' = 'Other' from patrols where id = 'not-mine')
    and exists (select from auth.users where id = :other) and exists (select from profiles where id = :other));

-- ── accounts deleted earlier ───────────────────────────────────────────────────────────────────
select t.ok(tbl || ': an account deleted earlier is cleaned up too', said !~ 'Old Name|uid-old' and said ~ 'anonymous')
from t.says where id = 'earlier';
select t.ok('its record is kept', payload #>> '{updates,0,body}' = 'kept') from nests where id = 'earlier';

-- ── the helper is not an API ───────────────────────────────────────────────────────────────────
select t.ok('the apps cannot call the helper', exists (select from pg_proc where proname = 'anonymous_nest')
    and not exists (select from pg_proc, unnest(array['anon', 'authenticated']) r
                    where proname = 'anonymous_nest' and has_function_privilege(r, oid, 'execute')));

\o
\pset format unaligned
\pset tuples_only on
select case when ok then 'ok   ' else 'FAIL ' end || name from t.result order by n;
do $$
declare failed int := (select count(*) from t.result where not ok);
begin
    if failed > 0 then raise exception '% of % checks failed', failed, (select count(*) from t.result); end if;
end $$;

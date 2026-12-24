-- Caretta Friends — deleting an account takes the person out of the records they leave behind.
--
-- 0006 keeps the nests, markers and patrols of a deleted account on the map and promises they are no
-- longer linked to the volunteer. It only cleared owner_id: the name they signed with and their uid stayed
-- in created_by and by_name, and inside the payload on the find and on every timeline entry, next to the
-- exact place. Now those become "anonymous" (a name the apps treat as nobody's) and null. What was seen,
-- where and when is untouched, as 0005 wants.
--
-- It also cleans the records of accounts deleted before this migration: every row without an owner. The
-- only other rows without one are from before sign-in existed, and 0009 retired those.
-- THAT PART CANNOT BE UNDONE: the names are gone. Take a backup first if anyone still needs them.
--
-- WHAT IS STILL THERE AFTERWARDS
--   • Photos. Their address in storage starts with the uid (`<uid>/<nest>/<photo>.jpg`), so the photos of
--     one deleted account can still be told to be one person's, though no longer whose. And the iOS camera
--     prints the volunteer's name into the picture itself.
--   • The track of a patrol they published, without a name.
--   • Names somebody typed into a note, a comment or, for other people, the excavation team.
--   • Records made under an anonymous uid before signing in to an EXISTING email account: the server
--     cannot know they were the same person. Same limit as in 0011.
--   • Copies on phones, below.
--
-- WHAT THE APPS ALREADY IN THE STORES SEE (Android 1.0.7, iOS 1.0.3): nothing breaks, deletion is the same
-- call. "Found by anonymous" replaces the name when they next sync. A phone that has the nest already keeps
-- the old name on its timeline entries, because those versions never replace an entry they have; the next
-- version takes the server's word for it.
--
-- To undo the function: run 0006 again. Idempotent. Test: supabase/tests/run.sh

begin;
set local lock_timeout = '3s';

-- A nest payload without `person`: their name and uid on the find, on their timeline entries, and their
-- name in the excavation team, which the form fills in for them. With no `person`, everybody who signed it.
create or replace function public.anonymous_nest(payload jsonb, person uuid)
returns jsonb
language plpgsql
immutable
set search_path = ''
as $$
declare
    names   text[] := '{}';
    entries jsonb  := '[]';
    entry   jsonb;
    name    text;
    team    text;
begin
    if jsonb_typeof(payload) is distinct from 'object' then return payload; end if;

    if person is null or payload ->> 'foundByUserId' = person::text then
        names := array_append(names, payload ->> 'foundBy');
        payload := payload || '{"foundBy": "anonymous", "foundByUserId": null}';
    end if;

    if jsonb_typeof(payload -> 'updates') = 'array' then
        for entry in select e from jsonb_array_elements(payload -> 'updates') with ordinality u(e, n) order by n loop
            if jsonb_typeof(entry) = 'object' and (person is null or entry ->> 'authorUserId' = person::text) then
                names := array_append(names, entry ->> 'author');
                entry := entry || '{"author": "anonymous", "authorUserId": null}';
            end if;
            entries := entries || jsonb_build_array(entry);
        end loop;
        payload := jsonb_set(payload, '{updates}', entries);
    end if;

    team := payload #>> '{excavation,team}';
    if team <> '' then
        foreach name in array names loop
            continue when coalesce(btrim(name), '') = '';
            -- As a whole word, and literally: a name may hold any character.
            team := regexp_replace(team,
                '(?<![[:alnum:]])' || regexp_replace(btrim(name), '([^[:alnum:][:space:]])', '\\\1', 'g') || '(?![[:alnum:]])',
                'anonymous', 'gi');
        end loop;
        payload := jsonb_set(payload, '{excavation,team}', to_jsonb(team));
    end if;
    return payload;
end;
$$;

revoke all on function public.anonymous_nest(jsonb, uuid) from public, anon, authenticated;

create or replace function public.delete_account()
returns void
language plpgsql
security definer
set search_path = public, auth
as $$
declare
    uid uuid := auth.uid();
begin
    if uid is null then
        raise exception 'delete_account: no authenticated user';
    end if;

    -- Keep the conservation record, take the person out of it. Only the owner writes to a row, so every
    -- signature in it is theirs, the ones from before the app stamped a uid as well.
    update nests
       set owner_id = null, created_by = 'anonymous', payload = anonymous_nest(payload, null)
     where owner_id = uid;
    update markers
       set owner_id = null,
           payload = case when jsonb_typeof(payload) = 'object' then payload || '{"createdBy": "anonymous"}' else payload end
     where owner_id = uid;
    update patrols
       set owner_id = null, by_name = 'anonymous',
           payload = case when jsonb_typeof(payload) = 'object' then payload || '{"by": "anonymous"}' else payload end
     where owner_id = uid;

    -- Except where an admin handed a nest over to somebody else: there, only what carries this uid.
    update nests
       set created_by = case when payload ->> 'foundByUserId' = uid::text then 'anonymous' else created_by end,
           payload = anonymous_nest(payload, uid)
     where payload @> jsonb_build_object('foundByUserId', uid)
        or payload @> jsonb_build_object('updates', jsonb_build_array(jsonb_build_object('authorUserId', uid)));

    -- profiles.id is text (device id in V1, auth uid once signed in) — match on the text form.
    delete from profiles where id = uid::text;

    -- Removes the identity itself: email, anonymous user, sessions and refresh tokens.
    delete from auth.users where id = uid;
end;
$$;

comment on function public.delete_account() is
    'Deletes the calling user''s account (auth.users + profile). Field records are kept without the '
    'person''s name and uid, per the project rule that observations are never destroyed.';

revoke all on function public.delete_account() from public, anon;
grant execute on function public.delete_account() to authenticated;

-- ── accounts deleted before this migration ────────────────────────────────────────────────────
update nests
   set created_by = 'anonymous', payload = anonymous_nest(payload, null)
 where owner_id is null
   and (created_by is distinct from 'anonymous' or payload is distinct from anonymous_nest(payload, null));
update markers
   set payload = payload || '{"createdBy": "anonymous"}'
 where owner_id is null and jsonb_typeof(payload) = 'object' and payload ->> 'createdBy' is distinct from 'anonymous';
update patrols
   set by_name = 'anonymous',
       payload = case when jsonb_typeof(payload) = 'object' then payload || '{"by": "anonymous"}' else payload end
 where owner_id is null and by_name is distinct from 'anonymous';

commit;

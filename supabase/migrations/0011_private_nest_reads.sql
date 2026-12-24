-- Caretta Friends — a PRIVATE nest or marker is readable only by the volunteer who recorded it.
--
-- 0003 let every signed-in account read every row, and sign-in is anonymous: installing the app was
-- enough to read the exact position of a nest its finder had marked 🔒 Private. The flag lived only in
-- the payload and nothing on the server looked at it. Now the read policy does:
--   • your own rows (owner_id = your uid): always readable, whatever their visibility, tombstones too
--   • everyone else's rows: only when PUBLIC. A payload with no visibility key was written before the
--     field existed and means PUBLIC (the client's default); any other value, null included, is hidden.
--   • project admins (dashboard / service role) bypass RLS and still see everything.
-- Writes are untouched. An upsert also has to pass the read policy, and the owner always does.
--
-- QUESTION FOR RUSTAM: should anyone besides its finder see a private nest in the app, for example a
-- verified community coordinator? Default until answered: no, only the finder, plus admins in the
-- dashboard. There is no membership or role the server can trust today (any signed-in account may write
-- community and beach), so a "yes" first needs a role that only an admin can grant.
--
-- WHAT THE APPS ALREADY IN THE STORES SEE (Android 1.0.7, iOS 1.0.3): nothing breaks and no update is
-- needed. They select the same columns and simply receive fewer rows.
--   • Other people's private nests and violation reports stop arriving, on the map and in every list.
--   • Your own private records still sync up and down under the account that recorded them. After a
--     reinstall with an anonymous account, or after deleting the account, they come back to nobody:
--     only an admin can read them.
--   • The same happens to private records made before signing in to an EXISTING email account: they belong
--     to the anonymous uid the phone had then, so they stay on that phone and no longer reach the
--     volunteer's other devices. An admin can hand them over:
--       update nests set owner_id = '<account uid>' where owner_id = '<old uid>';  -- markers alike
--     Saving the current account under an email keeps the uid and is not affected.
--   • A private record of someone else that a phone cached BEFORE this migration stays on that phone.
--     The merge is a union, so the server cannot take it back, not even by deleting the record: the
--     tombstone of a private row is hidden as well, because the row still carries its coordinates.
--     Tombstones of public rows reach every phone as before (pullDeletedIds).
--   • A phone no longer knows the codes and positions of other people's private nests, so it can reuse
--     such a code (GZP-31 twice) and cannot warn that the spot is already recorded.
--
-- To undo: the same two ALTER POLICY statements with `using (true)`; the spatial indexes are in 0001
-- and 0004, and `set statistics -1` lets ANALYZE measure a column again.
-- Idempotent. Test: supabase/tests/run.sh
--
-- All or nothing, and it waits at most 3 seconds for each lock: a waiting exclusive lock holds up every
-- query the apps send after it. If it stops with "canceling statement due to lock timeout", run it again.

begin;
set local lock_timeout = '3s';

alter policy nests_select on nests using (
    owner_id = (select auth.uid())
    or case when payload ? 'visibility' then payload ->> 'visibility' = 'PUBLIC' else true end
);

alter policy markers_select on markers using (
    owner_id = (select auth.uid())
    or case when payload ? 'visibility' then payload ->> 'visibility' = 'PUBLIC' else true end
);

-- nests_near() and markers_near() run as the caller, so the policies above already cover them. This
-- view ran as its owner and counted private nests per beach for anyone; now it counts what the caller
-- may read. Admin dashboards still get full totals.
alter view beach_nest_stats set (security_invoker = true);

-- PostGIS ships helpers in public (_postgis_index_extent, _postgis_stats, ST_EstimatedExtent) that read a
-- column's index and statistics without asking RLS, and the bare anon key may run them: the "extent" of a
-- table with one nest is that nest's position. The extension's owner is not us on Supabase, so revoking
-- them here could silently do nothing. Take away what they read instead. Nothing in the app calls
-- nests_near() or markers_near(), and they still work: tables this small do not need the index.
drop index if exists nests_geog_gix;
drop index if exists markers_geog_gix;
--
-- The planner leaks the same way. For lat, lng and the text its finder typed or signed (code, created_by,
-- note) it looks up statistics even when RLS hides the row, so the estimated row count of "lat < X"
-- (EXPLAIN, or Prefer: count=planned over REST) moves when X passes a hidden nest. payload has the same
-- position, but its operators are not leakproof and Postgres then ignores the statistics.
--
-- Left open: beach_id and owner_id keep their statistics (a view and the policies hold on to them), so
-- estimates can still tell roughly how many hidden records a beach or a volunteer has, not where they are.
--
-- "Changing" a column to its own type rewrites nothing and drops its old statistics; target 0 makes
-- ANALYZE collect no new ones. The app never filters on these columns, so no query gets slower.
alter table nests
    alter column geog type geography(Point, 4326), alter column geog set statistics 0,
    alter column lat  type double precision,       alter column lat  set statistics 0,
    alter column lng  type double precision,       alter column lng  set statistics 0,
    alter column code type text,                   alter column code set statistics 0,
    alter column created_by type text,             alter column created_by set statistics 0;
alter table markers
    alter column geog type geography(Point, 4326), alter column geog set statistics 0,
    alter column lat  type double precision,       alter column lat  set statistics 0,
    alter column lng  type double precision,       alter column lng  set statistics 0,
    alter column note type text,                   alter column note set statistics 0;

commit;

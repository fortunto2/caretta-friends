-- What an account deleted under 0006 left behind. Synthetic. Two runs of 0012 must not change it twice.
insert into nests (id, lat, lng, created_by, payload) values
    ('earlier', 10, 20, 'Old Name', '{"foundBy": "Old Name", "foundByUserId": "uid-old", "updates":
        [{"id": "u1", "author": "Old Name", "authorUserId": "uid-old", "body": "kept"}]}');
insert into markers (id, lat, lng, payload) values ('earlier', 10, 20, '{"createdBy": "Old Name"}'), ('empty', 10, 20, null);
insert into patrols (id, by_name, payload) values ('earlier', 'Old Name', '{"by": "Old Name"}');

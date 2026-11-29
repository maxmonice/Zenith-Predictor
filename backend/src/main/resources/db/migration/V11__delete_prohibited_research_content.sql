-- V11: delete research content collected from sources whose terms prohibit automated collection (approved 2026-11-29).
-- No copy of the deleted content is kept. Source and feed rows stay, disabled, with their terms classification.
--
-- Guarded: runs inside Flyway's transaction and aborts (rolling everything back) unless it finds exactly the approved
-- set (735 documents and 735 sightings) or nothing at all (a fresh database), or if anything other than
-- document_sighting references document.
do $$
declare
    docs        bigint;
    sightings   bigint;
    foreign_fks text;
begin
    select string_agg(conrelid::regclass || '.' || conname, ', ') into foreign_fks
    from pg_constraint
    where contype = 'f' and confrelid = 'document'::regclass and conrelid <> 'document_sighting'::regclass;
    if foreign_fks is not null then
        raise exception 'V11 aborted: unexpected foreign keys referencing document: %', foreign_fks;
    end if;

    select count(*) into docs
    from document d join source s on s.id = d.source_id
    where s.terms_status = 'PROHIBITED';
    select count(*) into sightings
    from document_sighting x
    where x.document_id in (select d.id from document d join source s on s.id = d.source_id where s.terms_status = 'PROHIBITED')
       or x.feed_id in (select f.id from feed f join source s on s.id = f.source_id where s.terms_status = 'PROHIBITED');
    if not ((docs = 0 and sightings = 0) or (docs = 735 and sightings = 735)) then
        raise exception 'V11 aborted: expected 735 documents and 735 sightings from PROHIBITED sources (or none), found % and %',
            docs, sightings;
    end if;

    delete from document_sighting x
    where x.document_id in (select d.id from document d join source s on s.id = d.source_id where s.terms_status = 'PROHIBITED')
       or x.feed_id in (select f.id from feed f join source s on s.id = f.source_id where s.terms_status = 'PROHIBITED');
    delete from document d using source s
    where s.id = d.source_id and s.terms_status = 'PROHIBITED';

    if exists (select 1 from document d join source s on s.id = d.source_id where s.terms_status = 'PROHIBITED')
       or exists (select 1 from document_sighting x join feed f on f.id = x.feed_id join source s on s.id = f.source_id
                  where s.terms_status = 'PROHIBITED') then
        raise exception 'V11 aborted: PROHIBITED content remains after deletion';
    end if;
    raise notice 'V11 deleted % documents and % sightings from PROHIBITED sources', docs, sightings;
end $$;

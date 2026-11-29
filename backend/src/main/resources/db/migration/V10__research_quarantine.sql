-- V10: quarantine content from sources whose terms prohibit automated collection. Additive; nothing is deleted.
-- Every research read (API, UI and later stages: dedup, coin matching, AI extraction) must use research_document,
-- never document directly. Documents of a PROHIBITED source stay stored, unreadable to the app, until you decide
-- whether to delete them (docs/PHASE3_DESIGN.md, retention).
create view research_document as
select d.*
from document d
join source s on s.id = d.source_id
where s.terms_status <> 'PROHIBITED';

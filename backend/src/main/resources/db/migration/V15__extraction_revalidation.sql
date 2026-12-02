-- V15: provenance and reproducibility for re-validated runs (docs/M3.3B_REEXTRACTION.md). Additive and backward
-- compatible: no run, claim, sentiment, decision or document is changed or deleted; every existing run becomes
-- origin 'MODEL' with no recorded candidate set.
--
-- A run made by re-validating a document's stored model answers with newer validator rules (no model call) is a NEW run
-- that points at the run whose raw_output it re-validated. The source run and its claims stay as history.
--
-- candidates: the document's coin candidates exactly as the validator was given them when the model answered. The
-- validator's output depends on them (which coins a claim may name, which sentiment rows are valid, which ambiguous
-- decisions exist, the regulator relevance tier), and document_coin is rebuilt in place by every re-analysis with no
-- history, so a re-validation that read it as it is now could change a result with no rule having changed. A
-- re-validation uses this snapshot, never today's rows.

alter table extraction_run
    add column origin              text not null default 'MODEL' check (origin in ('MODEL', 'REVALIDATION')),
    add column derived_from_run_id bigint,
    add column candidates          jsonb;

-- A derived run must belong to the same document as its source (composite reference), must be newer than its source
-- (which also rules out self-reference and any cycle, so the lineage is always a finite chain back to a MODEL run), and
-- exactly the REVALIDATION runs have a source and a recorded candidate set. Deleting a source run is refused while a
-- derived run points at it: history is never silently cut.
alter table extraction_run add constraint extraction_run_id_document unique (id, document_id);
alter table extraction_run add constraint extraction_run_derived_fk
    foreign key (derived_from_run_id, document_id) references extraction_run (id, document_id);
alter table extraction_run add constraint extraction_run_derived_older check (derived_from_run_id < id);
alter table extraction_run add constraint extraction_run_origin_consistent
    check ((origin = 'REVALIDATION') = (derived_from_run_id is not null));
alter table extraction_run add constraint extraction_run_derived_candidates
    check (origin = 'MODEL' or candidates is not null);

create index extraction_run_derived on extraction_run (derived_from_run_id) where derived_from_run_id is not null;
create index extraction_run_validator on extraction_run (validator_version);

comment on column extraction_run.origin is 'MODEL: the model produced raw_output in this run. REVALIDATION: raw_output was copied from derived_from_run_id and re-validated; no model was called.';
comment on column extraction_run.candidates is 'The coin candidates the validator was given, [{coinId, symbol, name, linked, ambiguousSpan}]. Null only on runs written before V15.';
comment on column extraction_run.validator_version is 'Composite: <validator version>+<evidence rules>+<relevance rules>, e.g. 4+s1-1+r1. Older runs hold the bare validator version.';

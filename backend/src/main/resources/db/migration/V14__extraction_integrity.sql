-- V14: M3.3a.1 extraction integrity (audit of 2026-11-29). Additive: no run, claim, sentiment, match or document is
-- deleted; V13 history is not rewritten. Aborts (rolling everything back) if existing data breaks a new rule.

do $$
begin
    if exists (select 1 from document_coin where method = 'LLM_CONFIRMED' or confirmed_by_run_id is not null) then
        raise exception 'V14 aborted: document_coin rows use the retired LLM_CONFIRMED path; move them to coin_confirmation first';
    end if;
    if exists (select 1 from document d left join extraction_run r on r.id = d.active_run_id
               where d.active_run_id is not null and (r.document_id is distinct from d.id or r.status not in ('OK', 'PARTIAL'))) then
        raise exception 'V14 aborted: a document''s active run belongs to another document or is not usable';
    end if;
end $$;

-- ---------------------------------------------------------------- runs: per-chunk diagnostics
-- [{chunk, start, end, outcome OK|CALL_FAILED|INVALID_JSON|SCHEMA_INVALID|NOT_ATTEMPTED, items, rejected, error}]
alter table extraction_run add column chunk_results jsonb not null default '[]';

-- ---------------------------------------------------------------- latest attempt, separate from the active result
-- active_run_id: the run reads use (promoted only when usable). last_attempt_*: the most recent attempt, whatever its
-- outcome. extraction_status (V13) is no longer written: it mixed the two.
alter table document
    add column last_attempt_status text check (last_attempt_status in ('OK', 'PARTIAL', 'INVALID', 'FAILED')),
    add column last_attempt_at     timestamptz,
    add column last_attempt_run_id bigint references extraction_run(id);
update document d set last_attempt_status = r.status, last_attempt_at = r.finished_at, last_attempt_run_id = r.id
from (select distinct on (document_id) id, document_id, status, finished_at from extraction_run order by document_id, id desc) r
where r.document_id = d.id;
comment on column document.extraction_status is 'Retired in V14 (mixed active result and latest attempt); see active_run_id and last_attempt_*';

-- An active run must belong to the same document and be usable: enforced at the database boundary too.
create function document_active_run_guard() returns trigger language plpgsql as $$
begin
    if new.active_run_id is not null and not exists (
        select 1 from extraction_run r where r.id = new.active_run_id and r.document_id = new.id and r.status in ('OK', 'PARTIAL')) then
        raise exception 'active run % is not a usable run of document %', new.active_run_id, new.id;
    end if;
    if new.last_attempt_run_id is not null and not exists (
        select 1 from extraction_run r where r.id = new.last_attempt_run_id and r.document_id = new.id) then
        raise exception 'last attempt run % does not belong to document %', new.last_attempt_run_id, new.id;
    end if;
    return new;
end $$;
create trigger document_active_run_guard before insert or update of active_run_id, last_attempt_run_id on document
    for each row execute function document_active_run_guard();

-- ---------------------------------------------------------------- claims: originating chunk, instruction flag
alter table claim
    add column chunk_index               integer check (chunk_index >= 0),       -- null for validator v1 rows
    add column contains_instruction_text boolean not null default false;

-- ---------------------------------------------------------------- sentiment: independent evidence per dimension
-- v1 rows keep their single shared evidence in field/span_start/evidence_span ("legacy"); v2 rows leave those null
-- and record each dimension's own passage. No dimension ever falls back to another's evidence.
alter table document_sentiment
    alter column field drop not null,
    alter column span_start drop not null,
    alter column evidence_span drop not null,
    alter column evidence_strength drop not null,
    add column chunk_index               integer check (chunk_index >= 0),
    add column contains_instruction_text boolean not null default false,
    add column tone_field                text check (tone_field in ('TITLE', 'TEXT')),
    add column tone_start                integer check (tone_start >= 0),
    add column tone_end                  integer,
    add column tone_evidence             text,
    add column tone_strength             text check (tone_strength in ('STRONG', 'SUPPORTED', 'WEAK')),
    add column market_field              text check (market_field in ('TITLE', 'TEXT')),
    add column market_start              integer check (market_start >= 0),
    add column market_end                integer,
    add column market_evidence           text,
    add column market_strength           text check (market_strength in ('STRONG', 'SUPPORTED', 'WEAK')),
    add column implication_field         text check (implication_field in ('TITLE', 'TEXT')),
    add column implication_start         integer check (implication_start >= 0),
    add column implication_end           integer,
    add column implication_evidence      text,
    add column implication_strength      text check (implication_strength in ('STRONG', 'SUPPORTED', 'WEAK')),
    add constraint document_sentiment_evidence_shape check (
        -- legacy v1 row: shared evidence only
        (evidence_span is not null and field is not null and span_start is not null and evidence_strength is not null
         and tone_evidence is null and implication_evidence is null and market_evidence is null)
        or
        -- v2 row: tone and implication always, market exactly when the article reports market sentiment
        (evidence_span is null and field is null and span_start is null and evidence_strength is null and chunk_index is not null
         and tone_evidence is not null and tone_field is not null and tone_start is not null and tone_end > tone_start and tone_strength is not null
         and implication_evidence is not null and implication_field is not null and implication_start is not null
             and implication_end > implication_start and implication_strength is not null
         and ((market_sentiment_reported = 'NONE_REPORTED')
              = (market_evidence is null and market_field is null and market_start is null and market_end is null and market_strength is null))
         and (market_evidence is null or market_end > market_start)));

-- ---------------------------------------------------------------- AI coin decisions, apart from deterministic matches
-- document_coin (M3.2) stays exactly as the matcher wrote it; re-analysis may rebuild it freely. Every validated decision
-- of a usable run is recorded here; the effective decision for a document is its active run's, unless reverted.
create table coin_confirmation (
    id                        bigint generated always as identity primary key,
    document_id               bigint not null references document(id),
    coin_id                   bigint not null references coin(id),
    run_id                    bigint not null references extraction_run(id),
    decision                  text not null check (decision in ('CONFIRM', 'REJECT', 'UNSURE')),
    field                     text not null check (field in ('TITLE', 'TEXT')),
    span_start                integer not null check (span_start >= 0),
    span_end                  integer not null,
    evidence_span             text not null,
    chunk_index               integer not null check (chunk_index >= 0),
    contains_instruction_text boolean not null default false,
    created_at                timestamptz not null,
    reverted_at               timestamptz,
    reverted_reason           text,
    check (span_end > span_start),
    check ((reverted_at is null) = (reverted_reason is null)),
    unique (run_id, coin_id)
);
create index coin_confirmation_document on coin_confirmation (document_id, coin_id);

-- The planned LLM_CONFIRMED method on document_coin is retired (it would overwrite the matcher's evidence, and
-- re-analysis rebuilds those rows): restore the M3.2 method list and keep the V13 column empty.
alter table document_coin drop constraint document_coin_method_check;
alter table document_coin add constraint document_coin_method_check
    check (method in ('OFFICIAL_FEED', 'CONTRACT', 'CASHTAG', 'NAME', 'ALIAS', 'TICKER'));
alter table document_coin add constraint document_coin_confirmed_by_run_retired check (confirmed_by_run_id is null);

create index document_sentiment_document on document_sentiment (document_id);

-- research_document exposes document's columns as of its creation: recreate it for the new ones.
drop view research_document;
create view research_document as
select d.*
from document d
join source s on s.id = d.source_id
where s.terms_status <> 'PROHIBITED';

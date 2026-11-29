-- V13: M3.3 AI extraction (docs/PHASE3_DESIGN.md §8.1). Additive. Runs and their results are never updated in place:
-- re-processing writes a new run, and document.active_run_id points at the run that reads use.

create table extraction_run (
    id                  bigint generated always as identity primary key,
    document_id         bigint not null references document(id),
    attempt             integer not null check (attempt >= 1),
    status              text not null check (status in ('OK', 'PARTIAL', 'INVALID', 'FAILED')),
    -- reproducibility: what produced this run
    model               text,
    model_digest        text,
    quantization        text,
    runtime_version     text,
    prompt_version      text not null,
    prompt_sha256       text not null,
    schema_version      text not null,
    validator_version   text not null,
    options             jsonb not null,
    input_sha256        text not null,                   -- of the exact title + text sent
    chunks              integer not null check (chunks >= 0),
    -- cost
    prompt_tokens       integer,
    output_tokens       integer,
    load_ms             bigint,
    prompt_ms           bigint,
    eval_ms             bigint,
    total_ms            bigint,
    -- audit
    raw_output          jsonb,                          -- the model's answers, one per chunk, as returned
    rejected_items      jsonb not null default '[]',    -- [{item, reason}]
    ambiguous_decisions jsonb not null default '[]',    -- validated CONFIRM/REJECT/UNSURE; applied in M3.3c
    error               text,
    started_at          timestamptz not null,
    finished_at         timestamptz not null
);
create index extraction_run_document on extraction_run (document_id, id desc);

create table claim (
    id                bigint generated always as identity primary key,
    run_id            bigint not null references extraction_run(id),
    document_id       bigint not null references document(id),
    ordinal           integer not null,
    text              text not null check (length(text) between 1 and 300),
    claim_type        text not null check (claim_type in ('FACT', 'ANNOUNCEMENT', 'ESTIMATE', 'FORECAST', 'OPINION')),
    category          text not null check (category in ('DEVELOPMENT', 'CATALYST', 'RISK', 'REGULATORY', 'SECURITY_INCIDENT',
                                                        'MARKET_MOVE', 'ADOPTION', 'OTHER')),
    attributed_to     text,
    time_reference    text,
    field             text not null check (field in ('TITLE', 'TEXT')),
    span_start        integer not null check (span_start >= 0),
    span_end          integer not null,
    evidence_span     text not null,
    evidence_strength text not null check (evidence_strength in ('STRONG', 'SUPPORTED', 'WEAK')),
    model_confidence  text check (model_confidence in ('HIGH', 'MEDIUM', 'LOW')),
    check (span_end > span_start),
    unique (run_id, ordinal)
);
create index claim_document on claim (document_id);

create table claim_coin (
    claim_id bigint not null references claim(id),
    coin_id  bigint not null references coin(id),
    primary key (claim_id, coin_id)
);
create index claim_coin_coin on claim_coin (coin_id);

-- Three separate dimensions, each with its own evidence: how it is written, what it reports traders feel, and the
-- direction of the factual impact. Labels only: no blended score.
create table document_sentiment (
    run_id                    bigint not null references extraction_run(id),
    document_id               bigint not null references document(id),
    coin_id                   bigint not null references coin(id),
    article_tone              text not null check (article_tone in ('POSITIVE', 'NEGATIVE', 'NEUTRAL', 'MIXED')),
    market_sentiment_reported text not null check (market_sentiment_reported in ('BULLISH', 'BEARISH', 'MIXED', 'NONE_REPORTED')),
    implication               text not null check (implication in ('POSITIVE', 'NEGATIVE', 'NEUTRAL', 'UNCLEAR')),
    field                     text not null check (field in ('TITLE', 'TEXT')),
    span_start                integer not null check (span_start >= 0),
    evidence_span             text not null,
    evidence_strength         text not null check (evidence_strength in ('STRONG', 'SUPPORTED', 'WEAK')),
    primary key (run_id, coin_id)
);

alter table document
    add column extraction_status   text check (extraction_status in ('DONE', 'FAILED')),
    add column extraction_attempts integer not null default 0,
    add column next_extraction_at  timestamptz,
    add column active_run_id       bigint references extraction_run(id);

-- Ambiguous coin mentions an extraction run confirmed (applied in M3.3c).
alter table document_coin drop constraint document_coin_method_check;
alter table document_coin add constraint document_coin_method_check
    check (method in ('OFFICIAL_FEED', 'CONTRACT', 'CASHTAG', 'NAME', 'ALIAS', 'TICKER', 'LLM_CONFIRMED'));
alter table document_coin add column confirmed_by_run_id bigint references extraction_run(id);

-- Human-approved evaluation labels for real stored documents: references (document id + evidence offsets), never copies.
create table eval_label (
    id          bigint generated always as identity primary key,
    document_id bigint not null references document(id),
    kind        text not null check (kind in ('CLAIM', 'SENTIMENT', 'COIN_DECISION')),
    label       jsonb not null,
    approved    boolean not null default false,
    approved_at timestamptz,
    note        text,
    created_at  timestamptz not null default now()
);

-- research_document exposes document's columns as they were when the view was created: recreate it for the new ones.
drop view research_document;
create view research_document as
select d.*
from document d
join source s on s.id = d.source_id
where s.terms_status <> 'PROHIBITED';

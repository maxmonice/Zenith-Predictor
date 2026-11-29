-- V5: staged ingestion (discovery → prioritized, resumable enrichment) under CoinPaprika's 60 requests/hour limit.
-- Additive only.

-- One row per discovery run; enrichment and verification are relative to the latest cycle.
create table universe_cycle (
    id            bigint generated always as identity primary key,
    provider      text not null,
    started_at    timestamptz not null,
    candidates    integer not null,
    status        text not null check (status in ('ENRICHING', 'COMPLETE')),
    completed_at  timestamptz
);

-- One row per asset of the primary provider: listing facts from the latest discovery plus per-part enrichment status.
-- *_success_at survive across cycles ("last successful update"); *_status is relative to cycle_id.
create table asset_enrichment (
    provider             text not null,
    external_id          text not null,
    cycle_id             bigint not null references universe_cycle(id),
    coin_id              bigint references coin(id),     -- null until identity is resolved
    symbol               text not null,
    name                 text not null,
    rank                 integer,
    price_usd            numeric(38,18),
    market_cap_usd       numeric(38,2),
    listed_since         date,
    priority             integer not null,
    discovery_result     text not null,                  -- 'CANDIDATE' or the listing-only rule that excluded it
    metadata_status      text not null check (metadata_status in ('PENDING', 'DONE', 'FAILED', 'NOT_NEEDED')),
    metadata_success_at  timestamptz,
    venues_status        text not null check (venues_status in ('PENDING', 'DONE', 'FAILED', 'NOT_NEEDED')),
    venues_success_at    timestamptz,
    volume_status        text not null check (volume_status in ('PENDING', 'DONE', 'FAILED', 'NOT_NEEDED')),
    volume_success_at    timestamptz,
    avg_volume_30d_usd   numeric(38,2),
    volume_method        text,                           -- 'PROVIDER_HISTORY' or 'OWN_SNAPSHOTS'
    candles_checked_at   timestamptz,                    -- last candle-source resolution for this asset
    attempts             integer not null default 0,
    next_attempt_at      timestamptz,
    last_error           text,
    updated_at           timestamptz not null default now(),
    primary key (provider, external_id)
);
create index asset_enrichment_queue on asset_enrichment (cycle_id, priority);

-- The provider's own trust verdict per venue row, so stored venues can be re-evaluated without another call.
alter table exchange_volume add column is_trusted boolean;

-- Every outbound call to a quota-limited provider, so the hourly budget survives restarts.
create table provider_request_log (
    id           bigint generated always as identity primary key,
    provider     text not null,
    requested_at timestamptz not null default now()
);
create index provider_request_log_window on provider_request_log (provider, requested_at desc);

-- Provider-imposed blocks (402/429 + Retry-After), honoured by every worker and across restarts.
create table provider_quota (
    provider      text primary key,
    blocked_until timestamptz,
    reason        text,
    updated_at    timestamptz not null default now()
);

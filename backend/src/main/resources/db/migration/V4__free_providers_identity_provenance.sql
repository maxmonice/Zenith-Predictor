-- V4: keyless providers (CoinPaprika primary, CoinLore cross-check), canonical identity, derived values, provenance.
-- Additive only: no existing row is deleted or rewritten except back-filling new columns' defaults.

insert into source (name, type, base_url, terms_notes) values
    ('CoinPaprika', 'DATA_PROVIDER', 'https://coinpaprika.com',
     'Free keyless plan: personal use only, 20,000 calls/month per IP per endpoint, 10 req/s. '
     || 'Requires a "Powered by CoinPaprika" credit. Free /tickers omits circulating_supply (derived instead).'),
    ('CoinLore', 'DATA_PROVIDER', 'https://www.coinlore.com',
     'Free keyless API, ~1 req/s recommended. Annotation-only cross-check in Zenith: never used by rules or scores.')
on conflict (name) do nothing;

-- Identity metadata used for safe cross-provider matching.
alter table coin add column asset_type text check (asset_type in ('coin', 'token'));

create table coin_contract (
    coin_id      bigint not null references coin(id),
    platform     text not null,            -- provider's network id, e.g. 'eth-ethereum'
    address      text not null,
    source_id    bigint not null references source(id),
    retrieved_at timestamptz not null,
    primary key (coin_id, platform, address)
);
create index coin_contract_address on coin_contract (lower(address));

-- Mappings are never deleted: they become INACTIVE with a reason. Only ACTIVE mappings must be unique.
alter table coin_provider_ref
    add column status text not null default 'ACTIVE' check (status in ('ACTIVE', 'INACTIVE')),
    add column match_method text not null default 'PRIMARY_CREATED' check (match_method in (
        'PRIMARY_CREATED', 'CONTRACT', 'NAME_SYMBOL_PRICE', 'NAME_SYMBOL', 'EXCHANGE_VERIFIED',
        'LEGACY_SYMBOL_PRICE', 'MANUAL')),
    add column inactive_reason text,
    add column updated_at timestamptz not null default now();
update coin_provider_ref set match_method = 'LEGACY_SYMBOL_PRICE' where quote_asset is not null;
alter table coin_provider_ref drop constraint if exists coin_provider_ref_provider_external_id_key;
create unique index coin_provider_ref_active_external on coin_provider_ref (provider, external_id) where status = 'ACTIVE';

-- Ambiguous matches wait here for a human; they are never linked automatically.
create table identity_review (
    id          bigint generated always as identity primary key,
    provider    text not null,
    external_id text not null,
    symbol      text,
    name        text,
    reason      text not null,
    candidates  jsonb not null default '[]',
    status      text not null default 'OPEN' check (status in ('OPEN', 'RESOLVED', 'DISMISSED')),
    created_at  timestamptz not null default now(),
    resolved_at timestamptz,
    resolution  text
);
create unique index identity_review_open on identity_review (provider, external_id) where status = 'OPEN';

-- Derived values carry their basis, formula and time; CoinLore results are annotations only.
alter table market_snapshot
    add column circulating_supply_basis text check (circulating_supply_basis in ('REPORTED', 'DERIVED')),
    add column fdv_basis text check (fdv_basis in ('REPORTED', 'DERIVED_MAX_SUPPLY', 'DERIVED_TOTAL_SUPPLY')),
    add column derivation text,
    add column derived_at timestamptz,
    add column cross_check_status text check (cross_check_status in ('OK', 'MISMATCH', 'UNMATCHED', 'UNAVAILABLE')),
    add column cross_check_note text;
update market_snapshot set circulating_supply_basis = 'REPORTED', fdv_basis = 'REPORTED'
    where circulating_supply_basis is null;

-- Candle provenance: exact market and provider open time. daily_candle has no writer before M2.3, so it is empty;
-- if rows ever existed these NOT NULL additions would abort the migration rather than invent values.
alter table daily_candle
    add column market_id text not null,
    add column open_time timestamptz not null,
    add column candle_kind text not null check (candle_kind in ('VENUE', 'AGGREGATED'));

alter table exchange_volume
    add column is_outlier boolean,
    add column volume_share numeric(9,4);

-- Last date every universe rule was evaluated on fresh data for this member. During provider outages a member is kept
-- only if this is at most 35 days old; stale evidence is never re-evaluated or re-saved as current.
alter table universe_membership add column last_confirmed date;
update universe_membership set last_confirmed = valid_from where valid_to is null and last_confirmed is null;

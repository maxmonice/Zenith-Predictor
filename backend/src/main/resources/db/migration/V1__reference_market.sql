-- Phase 2 / M2.1: reference, market, users and job tables (docs/ARCHITECTURE.md §8.1, §8.2, §8.7).
-- Prices and supplies are numeric(38,18): crypto needs both 10^12 supplies and 10^-8 prices.
-- All timestamps are timestamptz (UTC); candle days are UTC dates.

create table source (
    id                bigint generated always as identity primary key,
    name              text not null unique,
    type              text not null check (type in ('NEWS','RESEARCH','CREATOR','COMMUNITY','OFFICIAL','DATA_PROVIDER')),
    base_url          text,
    credibility_prior numeric(4,3) check (credibility_prior between 0 and 1),
    terms_notes       text
);

create table coin (
    id            bigint generated always as identity primary key,
    symbol        text not null,               -- not unique: tickers collide across crypto
    name          text not null,
    chain_native  boolean not null default false,
    genesis_date  date,
    is_stablecoin boolean not null default false,
    status        text not null default 'ACTIVE' check (status in ('ACTIVE','DELISTED')),
    created_at    timestamptz not null default now()
);

create table coin_provider_ref (
    coin_id     bigint not null references coin(id),
    provider    text not null,
    external_id text not null,
    primary key (coin_id, provider),
    unique (provider, external_id)
);

create table category (
    id      bigint generated always as identity primary key,
    name    text not null unique,
    profile text not null check (profile in ('MAJOR','PLATFORM','DEFI','INFRA','MEME','OTHER'))
);

create table coin_category (
    coin_id      bigint not null references coin(id),
    category_id  bigint not null references category(id),
    source_id    bigint not null references source(id),
    retrieved_at timestamptz not null,
    primary key (coin_id, category_id)
);

create table universe_membership (
    id           bigint generated always as identity primary key,
    coin_id      bigint not null references coin(id),
    valid_from   date not null,
    valid_to     date,
    rule_version text not null,
    reason       text not null,
    check (valid_to is null or valid_to > valid_from)
);
create unique index universe_membership_one_open on universe_membership (coin_id) where valid_to is null;

create table daily_candle (
    coin_id      bigint not null references coin(id),
    day          date not null,
    open         numeric(38,18),
    high         numeric(38,18),
    low          numeric(38,18),
    close        numeric(38,18) not null check (close > 0),
    volume_usd   numeric(38,2) check (volume_usd >= 0),
    source_id    bigint not null references source(id),
    retrieved_at timestamptz not null,
    quality      text not null check (quality in ('FULL','CLOSE_ONLY','DISAGREEMENT')),
    primary key (coin_id, day, source_id),
    check (quality <> 'FULL' or (open is not null and high is not null and low is not null)),
    check (low is null or low > 0),
    check (high is null or low is null or high >= low)
);

create table market_snapshot (
    id                  bigint generated always as identity primary key,
    coin_id             bigint not null references coin(id),
    captured_at         timestamptz not null,
    price_usd           numeric(38,18) not null check (price_usd > 0),
    price_php           numeric(38,18) check (price_php > 0),
    market_cap_usd      numeric(38,2) check (market_cap_usd >= 0),
    fdv_usd             numeric(38,2) check (fdv_usd >= 0),
    volume_24h_usd      numeric(38,2) check (volume_24h_usd >= 0),
    rank                integer check (rank > 0),
    circulating_supply  numeric(38,18) check (circulating_supply >= 0),
    total_supply        numeric(38,18) check (total_supply >= 0),
    max_supply          numeric(38,18) check (max_supply >= 0),
    provider_updated_at timestamptz,
    source_id           bigint not null references source(id),
    retrieved_at        timestamptz not null,
    unique (coin_id, captured_at, source_id)
);
create index market_snapshot_coin_time on market_snapshot (coin_id, captured_at desc);

create table global_snapshot (
    id                  bigint generated always as identity primary key,
    captured_at         timestamptz not null,
    total_mcap_usd      numeric(38,2) not null check (total_mcap_usd > 0),
    total_volume_usd    numeric(38,2) check (total_volume_usd >= 0),
    btc_dominance       numeric(7,4) check (btc_dominance between 0 and 100),
    eth_dominance       numeric(7,4) check (eth_dominance between 0 and 100),
    stablecoin_mcap_usd numeric(38,2) check (stablecoin_mcap_usd >= 0),
    source_id           bigint not null references source(id),
    retrieved_at        timestamptz not null,
    unique (captured_at, source_id)
);

create table exchange_volume (
    id          bigint generated always as identity primary key,
    coin_id     bigint not null references coin(id),
    captured_at timestamptz not null,
    exchange    text not null,
    pair        text not null,
    volume_usd  numeric(38,2) not null check (volume_usd >= 0),
    trust_score text,
    source_id   bigint not null references source(id)
);
create index exchange_volume_coin_time on exchange_volume (coin_id, captured_at desc);

create table usd_php_rate (
    day          date not null,
    rate         numeric(20,8) not null check (rate > 0),
    source_id    bigint not null references source(id),
    retrieved_at timestamptz not null,
    primary key (day, source_id)
);

create table app_user (
    id            bigint generated always as identity primary key,
    username      text not null unique,
    password_hash text not null,
    created_at    timestamptz not null default now()
);

create table job_run (
    id             bigint generated always as identity primary key,
    job_name       text not null,
    started_at     timestamptz not null,
    finished_at    timestamptz,
    status         text not null check (status in ('RUNNING','SUCCEEDED','FAILED')),
    items_ok       integer not null default 0,
    items_rejected integer not null default 0,
    error          text
);
create index job_run_name_time on job_run (job_name, started_at desc);

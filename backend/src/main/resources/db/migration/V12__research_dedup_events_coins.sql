-- V12: M3.2 near-duplicate detection, events and coin matching (docs/PHASE3_DESIGN.md §6–7). Additive.

create table event (
    id                       bigint generated always as identity primary key,
    title                    text not null,
    origin_document_id       bigint not null,
    first_seen_at            timestamptz not null,
    last_seen_at             timestamptz not null,
    independent_origin_count integer not null check (independent_origin_count >= 1),
    status                   text not null check (status in ('UNCONFIRMED', 'CONFIRMED', 'CONFLICTING')),
    updated_at               timestamptz not null
);

alter table document
    add column simhash          bigint,
    add column duplicate_of     bigint references document(id),
    add column event_id         bigint references event(id),
    add column analysis_version integer,                    -- null: not analysed yet; lower than current: re-analyse
    add column analysed_at      timestamptz,
    add check (duplicate_of is null or duplicate_of <> id);
alter table event add constraint event_origin_document_fk foreign key (origin_document_id) references document(id);
create index document_pending_analysis on document (id) where analysis_version is null;
create index document_event on document (event_id);

-- Every read of research content stays behind the quarantine (V10): recreate the view with the new columns.
drop view research_document;
create view research_document as
select d.*
from document d
join source s on s.id = d.source_id
where s.terms_status <> 'PROHIBITED';

-- Curated aliases, keyed by the coin's symbol + name (resolved at run time to current members; coins are created at
-- run time, so ids are not known here). The coin's own name, ticker and cashtag are implicit aliases; rows here add
-- more, or mark an implicit one ambiguous. kind BLOCK: a phrase that is consumed without linking any coin, so
-- "Ethereum Classic" never counts as Ethereum.
create table coin_alias (
    id          bigint generated always as identity primary key,
    coin_symbol text,
    coin_name   text,
    alias       text not null,
    kind        text not null check (kind in ('NAME', 'TICKER', 'PROJECT', 'BLOCK')),
    ambiguous   boolean not null default false,
    note        text,
    check ((kind = 'BLOCK') = (coin_symbol is null and coin_name is null)),
    unique (coin_symbol, coin_name, alias, kind)
);

create table document_coin (
    document_id   bigint not null references document(id),
    coin_id       bigint not null references coin(id),
    status        text not null check (status in ('LINKED', 'AMBIGUOUS')),
    method        text not null check (method in ('OFFICIAL_FEED', 'CONTRACT', 'CASHTAG', 'NAME', 'ALIAS', 'TICKER')),
    in_title      boolean not null,
    field         text check (field in ('TITLE', 'TEXT')),     -- null only for OFFICIAL_FEED
    span_start    integer check (span_start >= 0),
    evidence_span text,
    low_relevance boolean not null default false,              -- market wrap listing 10+ coins
    primary key (document_id, coin_id),
    check ((method = 'OFFICIAL_FEED') = (field is null))
);
create index document_coin_coin on document_coin (coin_id, status);

insert into coin_alias (coin_symbol, coin_name, alias, kind, ambiguous, note) values
    -- Tickers that are also ordinary words, abbreviations or other names: AMBIGUOUS unless a strong match agrees.
    ('LINK', 'Chainlink', 'LINK', 'TICKER', true, 'English word'),
    ('UNI', 'Uniswap', 'UNI', 'TICKER', true, 'abbreviation of university'),
    ('NEAR', 'Near Protocol', 'NEAR', 'TICKER', true, 'English word'),
    ('SUI', 'Sui', 'SUI', 'TICKER', true, 'Latin word; also the coin name'),
    ('TAO', 'BitTensor', 'TAO', 'TICKER', true, 'philosophy term, surname'),
    ('ENA', 'Ethena', 'ENA', 'TICKER', true, 'acronym, given name'),
    ('HYPE', 'Hyperliquid', 'HYPE', 'TICKER', true, 'English word'),
    ('GRAM', 'Gram (prev. Toncoin)', 'GRAM', 'TICKER', true, 'unit of mass'),
    ('ADA', 'Cardano', 'ADA', 'TICKER', true, 'Americans with Disabilities Act, given name'),
    ('DOGE', 'Dogecoin', 'DOGE', 'TICKER', true, 'U.S. Department of Government Efficiency'),
    ('JST', 'JUST', 'JST', 'TICKER', true, 'Japan Standard Time'),
    ('TRX', 'TRON', 'TRX', 'TICKER', true, 'fitness brand'),
    -- Names that are ordinary words.
    ('AVAX', 'Avalanche', 'Avalanche', 'NAME', true, 'English word'),
    ('XLM', 'Stellar', 'Stellar', 'NAME', true, 'English adjective'),
    ('QNT', 'Quant', 'Quant', 'NAME', true, 'finance job title'),
    ('JST', 'JUST', 'JUST', 'NAME', true, 'English word'),
    ('PEPE', 'Pepe', 'Pepe', 'NAME', true, 'given name, meme character'),
    ('SUI', 'Sui', 'Sui', 'NAME', true, 'Latin word (sui generis)'),
    ('ETH', 'Ethereum', 'Ether', 'NAME', true, 'also a chemical'),
    -- Extra strong aliases.
    ('GRAM', 'Gram (prev. Toncoin)', 'Toncoin', 'PROJECT', false, 'former name'),
    ('GRAM', 'Gram (prev. Toncoin)', 'Gram', 'NAME', true, 'unit of mass'),
    ('NEAR', 'Near Protocol', 'NEAR Protocol', 'PROJECT', false, null),
    ('QNT', 'Quant', 'Quant Network', 'PROJECT', false, null),
    ('XLM', 'Stellar', 'Stellar Development Foundation', 'PROJECT', false, null),
    ('XLM', 'Stellar', 'Stellar Lumens', 'PROJECT', false, null),
    ('AVAX', 'Avalanche', 'Ava Labs', 'PROJECT', false, null),
    ('ENA', 'Ethena', 'USDe', 'PROJECT', false, 'Ethena''s stablecoin'),
    ('HYPE', 'Hyperliquid', 'HyperEVM', 'PROJECT', false, null),
    ('LINK', 'Chainlink', 'Chainlink Labs', 'PROJECT', false, null),
    ('UNI', 'Uniswap', 'Uniswap Labs', 'PROJECT', false, null),
    ('ONDO', 'Ondo', 'Ondo Finance', 'PROJECT', false, null),
    ('TAO', 'BitTensor', 'Bittensor', 'PROJECT', false, 'usual spelling'),
    ('SHIB', 'Shiba Inu', 'Shibarium', 'PROJECT', false, null),
    ('VVV', 'Venice Token', 'Venice AI', 'PROJECT', false, null),
    ('SUI', 'Sui', 'Sui Network', 'PROJECT', false, null),
    ('SUI', 'Sui', 'Sui blockchain', 'PROJECT', false, null),
    ('SUI', 'Sui', 'Mysten Labs', 'PROJECT', false, null),
    ('AVAX', 'Avalanche', 'Avalanche network', 'PROJECT', false, null),
    ('AVAX', 'Avalanche', 'Avalanche blockchain', 'PROJECT', false, null),
    ('XLM', 'Stellar', 'Stellar network', 'PROJECT', false, null),
    (null, null, 'Bitcoin Magazine', 'BLOCK', false, 'publication name'),
    -- Phrases that contain a member's name but are not that coin.
    (null, null, 'Ethereum Classic', 'BLOCK', false, 'ETC, not a member'),
    (null, null, 'Bitcoin SV', 'BLOCK', false, 'BSV'),
    (null, null, 'Bitcoin Gold', 'BLOCK', false, 'BTG'),
    (null, null, 'Wrapped Bitcoin', 'BLOCK', false, 'WBTC, excluded category'),
    (null, null, 'Wrapped Ether', 'BLOCK', false, 'WETH'),
    (null, null, 'Pepe the Frog', 'BLOCK', false, 'meme character'),
    (null, null, 'Department of Government Efficiency', 'BLOCK', false, 'U.S. agency');

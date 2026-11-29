-- V8: Phase 3 / M3.1 research feeds and documents (docs/PHASE3_DESIGN.md §3). Additive only.

-- Publishers reuse `source`. REGULATOR joins the allowed types; terms are recorded per source.
alter table source drop constraint source_type_check;
alter table source add constraint source_type_check
    check (type in ('NEWS','RESEARCH','CREATOR','COMMUNITY','OFFICIAL','REGULATOR','DATA_PROVIDER'));
alter table source
    add column terms_url        text,
    add column terms_checked_at date,
    -- HEADLINE_ONLY: keep title + link only. EXCERPT: keep the feed's own text for analysis, display an excerpt + link.
    add column content_policy   text check (content_policy in ('HEADLINE_ONLY', 'EXCERPT')),
    add column self_interested  boolean not null default false;

create table feed (
    id                   bigint generated always as identity primary key,
    source_id            bigint not null references source(id),
    kind                 text not null check (kind in ('RSS', 'ATOM', 'GITHUB_RELEASES', 'DISCOURSE', 'YOUTUBE', 'GDELT_QUERY')),
    url                  text not null unique,
    coin_id              bigint references coin(id),          -- set for a project's own feed
    poll_minutes         integer not null default 30 check (poll_minutes between 5 and 10080),
    enabled              boolean not null default true,
    etag                 text,
    last_modified        text,
    last_polled_at       timestamptz,
    last_success_at      timestamptz,
    consecutive_failures integer not null default 0,
    last_error           text,
    created_at           timestamptz not null default now()
);

create table document (
    id                 bigint generated always as identity primary key,
    source_id          bigint not null references source(id),
    first_feed_id      bigint not null references feed(id),
    url                text not null,                                 -- as published
    canonical_url      text not null,
    canonical_url_hash text not null unique,                          -- sha-256 hex of canonical_url
    title              text not null,
    excerpt            text,                                          -- plain text, ≤ 400 chars
    text               text,                                          -- plain text the feed itself provided
    text_origin        text not null check (text_origin in ('FEED', 'NONE')),
    author             text,
    language           text,
    categories         text[] not null default '{}',
    published_at       timestamptz,
    published_at_basis text not null check (published_at_basis in ('PROVIDER', 'RETRIEVED')),
    retrieved_at       timestamptz not null,
    content_hash       text not null,                                 -- sha-256 hex of title + text, for later change detection
    check (text_origin = 'NONE' or text is not null)
);
create index document_published on document (coalesce(published_at, retrieved_at) desc);
create index document_source on document (source_id);

-- Every time a feed lists a document (syndication, re-listing, URL variants): nothing a feed lists is lost.
create table document_sighting (
    document_id bigint not null references document(id),
    feed_id     bigint not null references feed(id),
    guid        text,
    first_seen_at timestamptz not null,
    primary key (document_id, feed_id)
);

-- Default sources and feeds (decision R3). Terms recorded as checked on 2026-11-29; "unverified" means no
-- feed-specific terms were found. Credibility priors come with their written basis in M3.4.
insert into source (name, type, base_url, terms_url, terms_checked_at, content_policy, self_interested, terms_notes) values
    ('CoinDesk', 'NEWS', 'https://www.coindesk.com', 'https://www.coindesk.com/terms/', date '2026-11-29', 'EXCERPT', false,
     'General Terms of Use (2025-11-14) do not mention feeds; automated feed reading unverified. Personal use; excerpt + link only.'),
    ('Cointelegraph', 'NEWS', 'https://cointelegraph.com', null, null, 'EXCERPT', false, 'Feed terms unverified. Personal use; excerpt + link only.'),
    ('Decrypt', 'NEWS', 'https://decrypt.co', null, null, 'EXCERPT', false, 'Feed terms unverified. Personal use; excerpt + link only.'),
    ('Bitcoin Magazine', 'NEWS', 'https://bitcoinmagazine.com', null, null, 'EXCERPT', false,
     'Feed carries full article text; terms unverified. Personal use; excerpt + link only.'),
    ('CryptoSlate', 'NEWS', 'https://cryptoslate.com', 'https://cryptoslate.com/feeds/', date '2026-11-29', 'EXCERPT', false,
     'Feeds page: for personal, informational and non-commercial reading; no licence to republish.'),
    ('The Block', 'NEWS', 'https://www.theblock.co', null, null, 'HEADLINE_ONLY', false,
     'Much content is paywalled: headline + link only, never bypassed.'),
    ('U.S. SEC', 'REGULATOR', 'https://www.sec.gov', null, null, 'EXCERPT', false,
     'U.S. government work (public domain). SEC asks automated clients to declare a user agent with contact details; '
     || 'Zenith sends a generic one and polls every 6 hours. Unresolved: add a contact if SEC blocks it.'),
    ('Bitcoin Core', 'OFFICIAL', 'https://github.com/bitcoin/bitcoin', null, null, 'EXCERPT', true, 'GitHub releases feed. Self-interested project source.'),
    ('go-ethereum', 'OFFICIAL', 'https://github.com/ethereum/go-ethereum', null, null, 'EXCERPT', true, 'GitHub releases feed. Self-interested project source.'),
    ('Ethereum Foundation Blog', 'OFFICIAL', 'https://blog.ethereum.org', null, null, 'EXCERPT', true, 'Official blog feed. Self-interested project source.'),
    ('Agave (Solana validator)', 'OFFICIAL', 'https://github.com/anza-xyz/agave', null, null, 'EXCERPT', true, 'GitHub releases feed. Self-interested project source.');

insert into feed (source_id, kind, url, coin_id, poll_minutes)
select s.id, f.kind, f.url, (select c.id from coin c where c.symbol = f.symbol and c.name = f.coin_name limit 1), f.poll
from (values
    ('CoinDesk', 'RSS', 'https://www.coindesk.com/arc/outboundfeeds/rss/', null, null, 30),
    ('Cointelegraph', 'RSS', 'https://cointelegraph.com/rss', null, null, 30),
    ('Decrypt', 'RSS', 'https://decrypt.co/feed', null, null, 30),
    ('Bitcoin Magazine', 'RSS', 'https://bitcoinmagazine.com/feed', null, null, 30),
    ('CryptoSlate', 'RSS', 'https://cryptoslate.com/feed/', null, null, 30),
    ('The Block', 'RSS', 'https://www.theblock.co/rss.xml', null, null, 30),
    ('U.S. SEC', 'RSS', 'https://www.sec.gov/news/pressreleases.rss', null, null, 360),
    ('Bitcoin Core', 'GITHUB_RELEASES', 'https://github.com/bitcoin/bitcoin/releases.atom', 'BTC', 'Bitcoin', 360),
    ('go-ethereum', 'GITHUB_RELEASES', 'https://github.com/ethereum/go-ethereum/releases.atom', 'ETH', 'Ethereum', 360),
    ('Ethereum Foundation Blog', 'RSS', 'https://blog.ethereum.org/feed.xml', 'ETH', 'Ethereum', 360),
    ('Agave (Solana validator)', 'GITHUB_RELEASES', 'https://github.com/anza-xyz/agave/releases.atom', 'SOL', 'Solana', 360)
) as f(source_name, kind, url, symbol, coin_name, poll)
join source s on s.name = f.source_name;

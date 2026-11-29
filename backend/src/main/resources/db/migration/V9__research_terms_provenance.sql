-- V9: M3.1 audit fixes. Additive; no documents are deleted.

-- 1. Terms status per source, enforced by the poller (RSS availability is not permission):
--    PERMITTED   terms allow automated personal reading
--    CONDITIONAL allowed only with a declared, identifying User-Agent (ZENITH_RESEARCH_CONTACT)
--    UNVERIFIED  no clause found either way; polled only when ZENITH_RESEARCH_ALLOW_UNVERIFIED=true
--    PROHIBITED  terms forbid automated collection; never polled
alter table source add column terms_status text not null default 'UNVERIFIED'
    check (terms_status in ('PERMITTED', 'CONDITIONAL', 'UNVERIFIED', 'PROHIBITED'));

update source set terms_status = v.status, terms_url = v.url, terms_checked_at = date '2026-11-29', terms_notes = v.notes
from (values
    ('CoinDesk', 'UNVERIFIED', 'https://www.coindesk.com/terms/',
     'Terms of Use (2025-11-14): no clause on feeds or automated access found in the excerpts read; full text not reviewed.'),
    ('Cointelegraph', 'PROHIBITED', 'https://cointelegraph.com/terms-and-privacy',
     'Terms: redistribution, reproduction and automated scraping are prohibited without prior written authorization.'),
    ('Decrypt', 'PROHIBITED', 'https://decrypt.co/terms-of-service',
     'Terms of Service (2020-10-12): no robots, scripts or other automated tools that data mine or scrape the content.'),
    ('Bitcoin Magazine', 'UNVERIFIED', 'https://bitcoinmagazine.com/terms-of-use',
     'Terms of Use (2025-02) excerpts do not mention feeds or automated access; BTC Inc terms (b.tc/terms) not reviewed.'),
    ('CryptoSlate', 'PERMITTED', 'https://cryptoslate.com/feeds/',
     'Feeds page: for personal, informational and non-commercial reading; no licence to republish. Excerpt + link only.'),
    ('The Block', 'PROHIBITED', 'https://www.theblock.co/terms-service',
     'Terms of Service (2026-04-08): systematic or automated data collection, including scraping and harvesting, is prohibited.'),
    ('U.S. SEC', 'CONDITIONAL', 'https://www.sec.gov/os/accessing-edgar-data',
     'Public-domain U.S. government work. Automated tools must declare a User-Agent with a name and contact email and stay '
     || 'under 10 requests/second; undeclared tools are blocked. Polled only when ZENITH_RESEARCH_CONTACT is set.'),
    ('Ethereum Foundation Blog', 'PROHIBITED', 'https://ethereum.org/terms-of-use/',
     'ethereum.org terms cover blog.ethereum.org: content CC BY 4.0, but the same terms forbid copying by bots or spiders '
     || 'without consent. Conflict unresolved: treated as prohibited.'),
    ('Bitcoin Core', 'UNVERIFIED', 'https://docs.github.com/en/site-policy/acceptable-use-policies/github-acceptable-use-policies',
     'GitHub Acceptable Use: scraping is allowed for research or archival purposes only; whether release Atom feeds count as scraping or as an API is unclear.'),
    ('go-ethereum', 'UNVERIFIED', 'https://docs.github.com/en/site-policy/acceptable-use-policies/github-acceptable-use-policies',
     'GitHub Acceptable Use: scraping is allowed for research or archival purposes only; whether release Atom feeds count as scraping or as an API is unclear.'),
    ('Agave (Solana validator)', 'UNVERIFIED', 'https://docs.github.com/en/site-policy/acceptable-use-policies/github-acceptable-use-policies',
     'GitHub Acceptable Use: scraping is allowed for research or archival purposes only; whether release Atom feeds count as scraping or as an API is unclear.')
) as v(name, status, url, notes)
where source.name = v.name;

update feed set enabled = false
where source_id in (select id from source where terms_status = 'PROHIBITED');

-- 2. Provenance: the exact URL each feed listed (two raw URLs can share one canonical document).
alter table document_sighting add column listed_url text;
update document_sighting x set listed_url = d.url from document d where d.id = x.document_id and x.feed_id = d.first_feed_id;

-- 3. Invariants the code already keeps, now enforced.
alter table document add constraint document_canonical_hash_matches
    check (canonical_url_hash = encode(sha256(convert_to(canonical_url, 'UTF8')), 'hex'));
alter table document add constraint document_published_basis_matches
    check ((published_at is null) = (published_at_basis = 'RETRIEVED'));

-- 4. One-time correction of a normalisation defect found in the audit: publisher footers stored as article text
--    (CryptoSlate "Read the full story on CryptoSlate…", WordPress "This post <title> first appeared on …"). Same rules as
--    BoilerplateCleaner; excerpt and content_hash are recomputed the same way as at ingestion.
create temp table v9_cleaned (id bigint primary key) on commit drop;
with u as (
    update document set text = btrim(regexp_replace(text, '\s*Read the full story on CryptoSlate\M.*$', ''))
    where source_id = (select id from source where name = 'CryptoSlate') and text ~ 'Read the full story on CryptoSlate\M'
    returning id)
insert into v9_cleaned select id from u;
-- WordPress footer, anchored on the document's own title so article text that mentions "the post" is never cut.
with f as (
    select id, x.footer
    from document, (values ('This post ', ' first appeared on '), ('The post ', ' appeared first on ')) as v(lead, verb),
         lateral (select v.lead || title || v.verb as footer) x
    where strpos(text, x.footer) > 0
      and substr(text, strpos(text, x.footer) + length(x.footer)) ~ '^[^.]{1,80}( and is written by [^.]{1,120})?\.?$'),
u as (
    update document d set text = btrim(left(d.text, strpos(d.text, f.footer) - 1)) from f where f.id = d.id
    returning d.id)
insert into v9_cleaned select id from u on conflict do nothing;
-- Text, origin, excerpt (same word-boundary cut as ResearchService.abbreviate, 400 chars) and hash in one statement.
update document d set
    text = nullif(d.text, ''),
    text_origin = case when nullif(d.text, '') is null then 'NONE' else 'FEED' end,
    excerpt = case
        when nullif(d.text, '') is null then null
        when length(d.text) <= 400 then d.text
        when strpos(reverse(left(d.text, 400)), ' ') > 0 and 400 - strpos(reverse(left(d.text, 400)), ' ') > 200
            then left(d.text, 400 - strpos(reverse(left(d.text, 400)), ' ')) || '…'
        else left(d.text, 399) || '…' end,
    content_hash = encode(sha256(convert_to(d.title || E'\n' || coalesce(nullif(d.text, ''), ''), 'UTF8')), 'hex')
from v9_cleaned c where c.id = d.id;

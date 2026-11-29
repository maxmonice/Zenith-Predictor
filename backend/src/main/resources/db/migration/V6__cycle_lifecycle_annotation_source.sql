-- V6: universe cycle lifecycle (SUPERSEDED, one active cycle per provider) and cross-check annotation provenance.
-- Additive only: no rows are deleted; existing statuses change only from ENRICHING to SUPERSEDED for cycles a newer one replaced.

alter table universe_cycle drop constraint universe_cycle_status_check;
alter table universe_cycle add constraint universe_cycle_status_check check (status in ('ENRICHING', 'COMPLETE', 'SUPERSEDED'));
alter table universe_cycle add column superseded_at timestamptz;

-- An open cycle with a newer cycle for the same provider was replaced when that cycle started.
update universe_cycle old
   set status = 'SUPERSEDED',
       superseded_at = (select min(n.started_at) from universe_cycle n where n.provider = old.provider and n.id > old.id)
 where old.status = 'ENRICHING'
   and exists (select 1 from universe_cycle n where n.provider = old.provider and n.id > old.id);

create unique index universe_cycle_one_active on universe_cycle (provider) where status = 'ENRICHING';

-- Who wrote the cross-check annotation and when. Annotations are never read by rules, ranking or scoring.
alter table market_snapshot
    add column cross_check_source_id bigint references source(id),
    add column cross_check_at timestamptz;

-- Until V6 the annotation was written in the same transaction as its snapshot, and CoinLore was the only cross-check
-- provider; backfill only rows whose note names CoinLore, so nothing is attributed by guess.
update market_snapshot
   set cross_check_source_id = (select id from source where name = 'CoinLore'),
       cross_check_at = retrieved_at
 where cross_check_status is not null
   and cross_check_note like '%CoinLore%';

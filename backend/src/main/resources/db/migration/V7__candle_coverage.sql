-- V7: candle ingestion (M2.3). Additive only.
-- Earliest day already requested from this exchange mapping, so a market listed after the backfill start is not
-- re-requested for days it cannot have. A new or replaced mapping (new row) starts its own backfill.
alter table coin_provider_ref add column candles_from date;

-- Reads by coin and day across sources (disagreement check, chart reads).
create index daily_candle_coin_day on daily_candle (coin_id, day);

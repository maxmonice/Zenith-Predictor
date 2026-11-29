-- Multi-provider market data (docs/ARCHITECTURE.md §2, §4): CoinMarketCap primary, Binance candles, Coinbase fallback.
insert into source (name, type, base_url, terms_notes) values
    ('CoinMarketCap', 'DATA_PROVIDER', 'https://coinmarketcap.com',
     'Basic (free): 15,000 credits/month, 50 req/min. Commercial use for one product allowed; no standalone redistribution.'),
    ('Binance', 'DATA_PROVIDER', 'https://www.binance.com',
     'Public market data via data-api.binance.vision, no key. Used for personal, non-commercial research only. '
     || 'Vision bulk data is CC BY-NC-SA 4.0 (attribute "Binance Vision").'),
    ('Coinbase', 'DATA_PROVIDER', 'https://www.coinbase.com',
     'Coinbase Exchange public candles, no key, 10 req/s per IP, 300 candles per request.');

-- Exchange mappings (provider = binance/coinbase) record the quote asset and how the mapping was verified.
-- Market data mappings (coinmarketcap/coingecko) leave these null.
alter table coin_provider_ref
    add column quote_asset text,
    add column verified_at timestamptz,
    add column verification text;

-- Candle prices stay in the market's own quote asset (USDT on Binance, USD on Coinbase); never mixed silently.
alter table daily_candle add column quote_asset text not null;

-- M2.2: CoinGecko is the primary market data provider (docs/ARCHITECTURE.md §2.1).
insert into source (name, type, base_url, terms_notes) values (
    'CoinGecko', 'DATA_PROVIDER', 'https://www.coingecko.com',
    'Demo API: 100 calls/min, 10k calls/month, 365-day history. Attribution required: "Data provided by CoinGecko".'
);

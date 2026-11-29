# Zenith Predictor

Crypto research and investment-intelligence platform. Architecture and roadmap: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Requirements

- JDK 21+ (`JAVA_HOME`; JDK 25 works — the build targets Java 21)
- Node 20+
- Docker Desktop (PostgreSQL and integration tests)

## Run locally

```powershell
Copy-Item .env.example .env   # then fill in DB_PASSWORD and the ZENITH_ADMIN_* values (no market-data key needed)
docker compose up -d          # PostgreSQL 16 on 127.0.0.1:5432
cd backend; .\gradlew.bat bootRun     # http://localhost:8080, applies Flyway migrations, creates the admin user
cd frontend; npm install; npm run dev # http://localhost:5173 (proxies /api to :8080)
```

## Web UI

After signing in (`npm run dev` in `frontend`, then http://localhost:5173): the universe table (rank, price, market cap, FDV, circulating supply with its basis, 24h volume, snapshot time, and badges for stale snapshots older than 36 hours, unverified members, missing price data or stale candles), a global market panel, and a page per coin (`#/coin/{id}`) with a daily candlestick chart (30D/90D/180D/1Y, hover or arrow-key readout, table view).

## Market data

All providers are free and need no API key by default. Each sits behind an interface and is chosen in `.env`.

| Role | Default | Alternatives | Key |
|---|---|---|---|
| Listings, price, market cap, volume, supply, tags, exchanges, global figures | CoinPaprika (keyless) | CoinMarketCap, CoinGecko (optional, disabled; need their own free keys) | none |
| Daily OHLCV candles (priority order) | Coinbase Exchange, then Binance | `ZENITH_CANDLE_PROVIDERS` | none |
| Cross-check (annotations only, never used by rules or scores) | CoinLore | `ZENITH_CROSSCHECK_PROVIDER=none` | none |

**Powered by CoinPaprika.** Market data is provided by [CoinPaprika](https://coinpaprika.com) (free plan, personal use only), with candles from Coinbase and Binance and cross-checks from CoinLore. Zenith is a personal, non-commercial tool.

- Circulating supply and FDV are **derived** (CoinPaprika's free plan omits them) and stored with their basis, formula and time.
- **CoinPaprika's free plan is limited to about 60 requests/hour per IP.** Zenith therefore builds the universe in stages (docs/ARCHITECTURE.md §2.1.1). Discovery uses 2 calls; per-coin enrichment then runs in the background within 40 calls/hour, resumes after restarts, and honours provider blocks.
- `GET /api/universe`: current members with latest snapshot, supply basis (`circulatingSupplyBasis`: `REPORTED` or `DERIVED`, with `derivation` and `derivedAt`), `verified` flag, cross-check annotation (`crossCheckSource`, `crossCheckAt`) and verified candle markets. `priceDataStatus` is `AVAILABLE` when a verified Coinbase/Binance market exists, else `UNAVAILABLE`; it never affects membership.
- `POST /api/universe/candles`: fetch missing complete daily candles for all members now (Coinbase and Binance public APIs; no aggregator quota). The scheduler runs this once per UTC day after 00:45 and retries failed series an hour later. New mappings backfill `ZENITH_CANDLE_BACKFILL_DAYS` (default 365) days; raising it fetches the older days once.
- `GET /api/universe/{coinId}/candles?from=YYYY-MM-DD&source=Coinbase|Binance`: daily candles, oldest first, from the highest-priority source with data unless `source` is given. Prices and `volumeQuote` are in `quoteAsset` (USD or USDT), never converted. `quality` is `FULL`, or `DISAGREEMENT` when the two exchanges' closes differ by more than 2% that day. Only complete UTC days are stored.
- `GET /api/universe/global`: latest total market cap, volume and BTC/ETH dominance. ETH dominance is derived (ETH market cap ÷ total, same capture) when the provider does not report it, and labelled `DERIVED`; stablecoin market cap stays empty when not reported.
- `GET /api/universe/enrichment`: per-coin enrichment progress for the current cycle, plus the remaining hourly budget and any provider block.
- `GET /api/universe/identity-reviews`: assets held back because their identity match was ambiguous.
- `POST /api/universe/discover` / `POST /api/universe/enrich` / `POST /api/universe/snapshot`: run a step now. The scheduler does all three automatically (every 5 minutes; discovery every 30 days; snapshot daily after 00:45 UTC). These need a signed-in session and the `X-XSRF-TOKEN` header. Every run is logged in `job_run`.
- **Scheduled ingestion is paused by default** (`ZENITH_INGESTION_PAUSED=true`), so starting the backend spends no provider quota. While paused, the scheduler makes no provider calls (market data or candles); stored data, API reads and queued enrichment are untouched, and the manual `POST` endpoints above still work when you call them. Set `ZENITH_INGESTION_PAUSED=false` and restart to let the scheduler continue the queued work.

## Tests

```powershell
cd backend; .\gradlew.bat test   # database tests run only when Docker is available (Testcontainers)
cd frontend; npm test; npm run build; npm run lint
```

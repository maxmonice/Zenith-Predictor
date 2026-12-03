# Zenith Predictor

Crypto research and investment-intelligence platform. Operations: [docs/RUNBOOK.md](docs/RUNBOOK.md). Architecture and roadmap: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md); Phase 3 (research) design: [docs/PHASE3_DESIGN.md](docs/PHASE3_DESIGN.md).

## Requirements

- JDK 25 (`JAVA_HOME`; the Gradle toolchain asks for 25 and compiles to Java 21; a JDK-21-only machine fails until the `shortcut:` line in `backend/build.gradle.kts` is changed to 21)
- Node 22.12+ (CI uses 22; `npm test` needs `--experimental-strip-types`, Node 22.6+)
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

An **Intelligence** page (`#/intelligence`, linked in the header) lists collected research documents, filterable by source type (news, official, regulator) with a search over titles and excerpts.

**Frontend build note:** `frontend/tsconfig.app.json` lists source files explicitly (`files`, not `include`) because the frontend files are cloud-sync placeholders that TypeScript skips when globbing. When you add a file under `frontend/src`, add it to `files`, or `npm run build` will not see it.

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
- **Scheduled ingestion is paused by default** (`ZENITH_INGESTION_PAUSED=true`), so starting the backend spends no provider quota. While ingestion is paused the scheduler makes no provider calls (market data, candles) and does not poll feeds; stored data, API reads and queued enrichment are untouched, and the manual `POST` endpoints above still work. Analysis of already stored research documents is a separate switch, `ZENITH_ANALYSIS_PAUSED` (default `false`): with jobs enabled the scheduler keeps analysing stored documents (database only, rule-based, no network, no LLM) even while ingestion is paused, writing derived rows (coin links, events, snapshots) to the database. Set `ZENITH_ANALYSIS_PAUSED=true` to stop that too. Each scheduler tick analyses at most `ZENITH_ANALYSIS_MAX_DOCUMENTS_PER_TICK` documents (default `200`, must be >= 1); the rest continue on later ticks, and the manual endpoints are not capped. Take a database dump before the first start with jobs enabled. Set `ZENITH_INGESTION_PAUSED=false` and restart to let the scheduler continue acquisition.

## Research feeds (Phase 3)

Zenith reads public RSS/Atom feeds (news, official project feeds, SEC press releases; no keys) and stores each article once, by canonical URL. It keeps only the text the feed itself provides, never the article page, and shows an excerpt plus a link. Known publisher footers are removed. Design: docs/PHASE3_DESIGN.md.

**A feed being public is not permission to read it automatically.** Each source has a `terms_status`, enforced on every poll (manual or scheduled) and shown by `GET /api/research/sources`:

| Status | Sources (checked 2026-11-29) | Polled |
|---|---|---|
| PERMITTED | CryptoSlate (feeds page: personal, non-commercial reading) | Yes |
| CONDITIONAL | U.S. SEC (automated tools must declare a name and contact email) | Only when `ZENITH_RESEARCH_CONTACT` is set; that value is sent to the SEC only |
| UNVERIFIED | CoinDesk, Bitcoin Magazine, GitHub release feeds (Bitcoin Core, go-ethereum, Agave) | Only when `ZENITH_RESEARCH_ALLOW_UNVERIFIED=true` |
| PROHIBITED | Cointelegraph, Decrypt, The Block, Ethereum Foundation Blog (terms forbid automated collection or copying) | Never |

- The check also applies by host: a prohibited publisher's feed cannot be added or polled under another source.
- `ZENITH_RESEARCH_CONTACT` must be a name and an email (`Jane Doe jane@example.org`); anything else is ignored and the SEC stays off.
- Every research read uses the `research_document` view, which excludes PROHIBITED sources, so any such content is **quarantined** (`GET /api/research/status` reports the count). The 735 documents collected before the terms check were deleted by migration V11 (approved 2026-11-29; no copy kept); the source and feed records remain, disabled.

- `GET /api/research/documents?sourceType=&q=&from=YYYY-MM-DD&limit=`: newest first (default: last 7 days).
- `GET /api/research/events?coinId=&from=` and `/events/{id}`: one row per story across publishers, with independent-source count and status (CONFIRMED: two or more publishers, a regulator, or the project's own feed). `GET /api/research/documents?coinId=` returns only documents LINKED to the coin; `/documents/{id}` shows each coin link with the matched text and offset.
- `POST /api/research/analyze` / `POST /api/research/reanalyze`: run the deduplication and coin-matching pass now (database only; it also runs after a manual `POST /api/research/poll`, and in the scheduler tick unless `ZENITH_ANALYSIS_PAUSED=true`). Re-analysis applies alias or universe changes; existing event memberships are kept. Ambiguous mentions (a ticker that is also a word, like LINK or DOGE) are never counted as coverage.
- AI extraction (M3.3, local model; **no model is configured yet**, so extraction waits; extraction is manual only, no scheduler step calls the model): `GET /api/research/claims?coinId=&category=&type=` (claims from each document's active run, always labelled `EXTRACTED_UNVERIFIED`, each with verbatim evidence, document offsets, chunk index, a strength computed by code, an instruction-text flag, the run status, the model, prompt and schema/validator versions that produced it), `GET /api/research/runs/{id}` (full run record as a typed camelCase object, including schema and validator versions, raw model output and every rejection with its reason), `GET /api/research/extraction/status`, `POST /api/research/extract?limit=` (default 10, max 100), `POST /api/research/documents/{id}/extract` and `POST /api/research/extraction/revalidate?limit=&dryRun=true&maxRemovalShare=0.10` (re-checks stored model answers under the current validator and relevance rules; no model is called; `dryRun=false` writes a new REVALIDATION run per document, earlier runs stay, and is refused when more than `maxRemovalShare` of the current claims would be removed). `GET /api/research/documents/{id}` also returns `extraction`: `state` (PENDING, NOT_ELIGIBLE, COMPLETE, PARTIAL or FAILED), the active run and the latest attempt reported separately, claims, sentiment with one evidence passage per dimension, and AI coin decisions (kept apart from the matcher's links, reversible). A failed re-extraction never hides an earlier successful result.
- `GET /api/research/sources`: sources with terms notes and content policy, and their feeds with health.
- `GET /api/research/status`: document count, failing feeds, last poll runs.
- `POST /api/research/poll`: poll every enabled feed now. The scheduler polls due feeds (default every 30 minutes; official and SEC feeds every 6 hours) unless `ZENITH_INGESTION_PAUSED=true`. Feed fetches follow at most 3 redirects, re-check every hop's address, pin the validated address for the connection (through a JDK resolver hook; if the hook is not active the fetch is refused with `pinning-unavailable` and no connection is made, there is no opt-out), stop reading at 5 MB and store only a fixed failure reason. **External polling is off by default** (`ZENITH_RESEARCH_EXTERNAL_POLLING=false`): a feed whose host resolves only to public addresses is refused with the reason `external-polling-disabled` (no connection), by the scheduler and by `POST /api/research/poll` alike, so a fresh database with its seeded real-URL feeds never reaches the internet by accident. Set it to `true` to arm real polling; loopback/private destinations (isolated test servers, the ES-1 gate) are unaffected. Logged URLs, error texts and API messages carry no userinfo, query or fragment. Polls use conditional GET; a failing feed backs off (interval doubles per failure, up to 24 hours).
- `POST /api/research/feeds` `{"source","kind","url","pollMinutes"}` and `PATCH /api/research/feeds/{id}` `{"enabled","pollMinutes"}`: add or change feeds.

## Configuration notes

- `zenith.http.connect-timeout` (default `10s`) and `zenith.http.read-timeout` (default `30s`) in `application.yml` apply to every outbound provider and feed HTTP call (`HttpTimeoutConfig`). A response slower than the read timeout fails and is retried by the existing paced retry.
- `zenith.llm.provider` defaults to `none` (`DisabledLlmClient`): no LLM is called. The Ollama adapter is opt-in (`zenith.llm.provider=ollama` plus `zenith.llm.ollama.model`) and is also used by the benchmark harness. Generation options are read as `zenith.llm.temperature` (0), `zenith.llm.seed` (7) and `zenith.llm.num-ctx` (8192) and recorded on every run; they are not listed in `application.yml`. `zenith.research.min-interval` (default `1s`) paces feed requests, also not listed there.

## Tests

```powershell
cd backend; .\gradlew.bat test   # database tests run only when Docker is available (Testcontainers)
cd frontend; npm test; npm run build; npm run lint
```

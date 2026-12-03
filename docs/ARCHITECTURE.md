# Zenith Predictor — Crypto Intelligence Architecture

Status: Phase 1 approved 2026-11-28; keyless provider revision approved 2026-11-29 (§2.1, §4). Phase 3 design approved 2026-11-29 (docs/PHASE3_DESIGN.md); M3.1 implemented (V8). Phase 2: M2.1 done. M2.2 staged ingestion implemented and tested (V4–V6); initial universe populated and verified live on 2026-11-29 (29 members, §2.1.1). M2.3 candle ingestion implemented (V7, §2.1.2). M2.4 UI implemented: universe table, global panel, coin page with candlestick chart.
**Current state (migration V15; M3.3b committed as 3fb15db on branch m3.3b-gate2, which is pushed but not merged to main):** Phase 3 is implemented through M3.3b (V8–V15: feeds, documents, events, coin matching, extraction foundation, re-validation); AI extraction is disabled in production (`DisabledLlmClient`). This document is the rev 2 design and is not rewritten milestone by milestone: where it differs from the code, the notes marked *Current state* or *Superseded* below and docs/PHASE3_DESIGN.md (authoritative for Phase 3) apply.
Scope: one investor, personal, non-commercial use. Cryptocurrency only — no stocks, ETFs or forex anywhere in the system.

> Zenith Predictor is a research tool, not licensed financial advice. It is designed to say "insufficient evidence" and "no attractive opportunities" often, and to measure its own accuracy publicly to its user.

---

## 0. Changelog (rev 1 → rev 2)

**Removed**
- Asset classes `STOCK`, `ETF`, `FX`; every stock/forex entity, factor and weight column.
- Providers: Financial Modeling Prep, ECB/Frankfurter, SEC EDGAR, Massive/Polygon, Twelve Data, Alpha Vantage, Finnhub (company news), FRED (dropped from MVP; may return later as a macro-liquidity input — see §9).
- Entities: `fundamental_snapshot` (company), `macro_series`/`macro_observation`, `fx_rate`, earnings-type `calendar_event`s.
- Stock/FX scoring (P/E, P/B, FCF, rate differentials), earnings-proximity veto, sector percentiles.
- Reuters/Bloomberg/WSJ/FT/CNBC/MarketWatch/Investing.com as named sources.

**Added**
- Crypto-native data model: `coin`, `coin_category`, `daily_candle` with per-field provenance, `market_snapshot` (supply, FDV, rank — CoinGecko only serves *current* values, so we must snapshot daily to build history), `global_snapshot` (total market cap, BTC/ETH dominance, stablecoin supply), `exchange_volume` (venue concentration), `unlock_event`, `onchain_metric`, `universe_membership` (survivorship-safe universe).
- Analysis modules: market regime (BTC/ETH/altcoin conditions, dominance), tokenomics, on-chain (interfaces first), crypto-specific risk (exchange concentration, wash-trade proxy, unlock exposure).
- Scoring: crypto factors (market structure, tokenomics, on-chain activity) + **market-regime gate** + category weight profiles.
- Ledger: `AMBIGUOUS` outcome when one daily candle touches both target and invalidation; `data_snapshot_hash` and model version on every prediction.
- Rule-based minimum asset universe (§7).
- Research sources: CoinDesk, Cointelegraph, The Block, Decrypt, crypto research publications, project announcements.

**Changed**
- Roadmap re-sequenced to your 6 phases (§13).
- PHP reporting kept, but sourced from CoinGecko (`vs_currency=php` / exchange-rate endpoint) instead of the ECB.
- Data budget: **$0/month for Phase 2**, likely $0–35 by Phase 4; main paid question is token-unlock data (§2.3).
- History constraint discovered: CoinGecko's free Demo plan only serves the **last 365 days**, and its `/ohlc` endpoint returns 4-day candles beyond 30 days. This drives a decision (§14, D1).

**Kept unchanged**
Modular monolith, Java 21 / Spring Boot 3 / Gradle / PostgreSQL 16, React + TS + Vite + Tailwind + TanStack Query + Lightweight Charts, Docker, provider interfaces, "numbers from code, words from the LLM", evidence-id citation validator, prompt-injection defences, immutable ledger, Caffeine instead of Redis, `@Scheduled` + `job_run`, session auth, no intraday.

---

## 1. Feasibility (crypto-only)

| Capability | Feasible? | Notes |
|---|---|---|
| Prices, market cap, volume, supply, FDV, rank, categories | **Yes, free** | CoinGecko Demo: 100 req/min, 10k calls/month, 365-day history. |
| True daily OHLC with multi-year history | **Yes, with a choice** | CoinGecko paid plan *or* free public exchange candle APIs (D1). |
| Dominance and supply *history* | **Only by recording it** | CoinGecko returns current values only. Snapshot daily from Phase 2 day one — every day not recorded is lost. |
| Technical analysis, volatility, Monte Carlo | **Yes** | Deterministic; quality depends on history length (D1). |
| Tokenomics: supply, inflation, FDV gap | **Yes** | Derived from our own supply snapshots. |
| Token unlocks / vesting | **Partially** | Good structured data is paid (DefiLlama Pro / Token Unlocks / Tokenomist). Free option: curated from official project docs for a small universe (D2). |
| Supply concentration (top holders) | **Partially** | Per-chain explorers; inconsistent and costly to do well. Phase 4+ for top ~10 assets only. |
| TVL, protocol fees/revenue | **Yes, free** | DefiLlama open API. Only meaningful for DeFi/L1/L2 assets. |
| Exchange flows, whale activity, active addresses | **Partially** | CryptoQuant free Basic (daily, BTC/ETH-centric, verify terms); Glassnode effectively paid. Interfaces first, data in Phase 4. |
| News, creators, sentiment | **Yes** | RSS (CoinDesk, Cointelegraph, Decrypt, The Block where available), Substack, Reddit (personal use), YouTube metadata. X only behind a spend cap. |
| Reliable price prediction | **No** | Crypto is more volatile and regime-driven than equities. We produce distributions and measure calibration. |

---

## 2. Data providers

Checked 2026-11-28; several prices come from third-party summaries. **Verify on the vendor page before paying.**

### 2.1 Market data (revised 2026-11-29: keyless providers only)

| Role | Provider | Verified access | Licence status |
|---|---|---|---|
| **Primary market data** | **CoinPaprika** free keyless (staged ingestion §2.1.1) (`/v1/tickers`, `/v1/coins/{id}`, `/v1/coins/{id}/markets`, `/v1/tickers/{id}/historical`, `/v1/global`) | No key. **60 requests/hour per IP soft limit (1-hour block), 25k/month hard limit**: these come from CoinPaprika's own 402 response on 2026-11-29. The pricing page says 20,000/month and 10 req/s, and per-endpoint monthly counters were seen in headers. Free `/tickers` omits circulating supply (derived = market_cap / price). OHLCV history is paid (402); daily ticks give 1 year | **Verified:** "Personal use", "Powered by CoinPaprika" credit required, "Nothing is billed automatically" (pricing page). **Unverified:** API terms text (page is a stub), automated-use wording, storage, withdrawal. Website terms forbid "automated data gathering"; assumed to cover the website, not the sold API |
| **Primary candles** | **Coinbase Exchange** (`/products`, `/products/{id}/candles`) | No key; 10 req/s per IP; 300 candles/request; BTC-USD from 2015-07-20 | Governed by Coinbase's Market Data Terms of Use (docs say so). **Text unread** (403 to automated fetch); readable in a browser |
| **Secondary candles** (when Coinbase lacks a market) | **Binance** `data-api.binance.vision` | No key; 6,000 weight/min per IP | Vision bulk data CC BY-NC-SA 4.0 (verified). REST API governed by Binance Product Terms of Use: **unread** (binance.com blocked in the Philippines) |
| **Cross-check, annotations only** | **CoinLore** `/api/tickers` | No key; ~1 req/s recommended; 100 per page | API page: "open… no API key", "100% free". Its terms forbid "automated bots, data mining, or scraping" with no API carve-out: **unresolved conflict** |
| Optional, disabled | CoinMarketCap, CoinGecko | Need their own free keys | Not required |

**Call budget:** see §2.1.1. Zenith caps itself at 40 CoinPaprika calls per rolling hour (`ZENITH_COINPAPRIKA_REQUESTS_PER_HOUR`), leaving headroom for other users on a shared IP.

**Identity and consistency rules (implemented in V4):**
- Only the primary provider creates coins. Others attach only when symbol, normalised name and either a shared contract address, or (both native) price within 2%, agree. Anything less certain goes to `identity_review` and is never linked automatically.
- Exchange mappings need: CoinPaprika's own venue list showing the coin on that exchange with the same BASE/QUOTE pair, the exchange close within 2%, and one coin per market. A rejected mapping becomes INACTIVE with a reason; outages leave mappings untouched. Implausibly small market lists and mass rejections count as provider anomalies.
- Derived circulating supply and FDV are stored with basis, formula and `derived_at`. Candles keep `market_id`, `open_time`, `quote_asset` and `candle_kind`.
- CoinLore results are stored only as `market_snapshot.cross_check_status/note`; no rule or score reads them, and a test asserts that decisions are identical whatever CoinLore says.
- Membership uses `last_confirmed`: when evidence is unavailable, a member is kept only if fully confirmed within 35 days. Nobody joins on incomplete evidence, and stale data is never re-saved as current.

### 2.1.1 Staged ingestion (V5)

The free CoinPaprika plan allows about 60 requests/hour per IP, so the universe is built in stages that each survive interruption:

| Stage | CoinPaprika calls | What it does |
|---|---|---|
| **Discovery** (`POST /api/universe/discover`; automatic when no cycle is younger than 30 days) | 2 (`/tickers` = top 2,000; `/global`) | Opens a `universe_cycle`; stores snapshots (derived supply/FDV) for the top 60 and the global figures; applies listing-only rules (valid data, ≥365 days of history); queues enrichment in `asset_enrichment` (priority BTC, ETH, then rank); admits BTC/ETH |
| **Enrichment** (scheduler every 5 min; `POST /api/universe/enrich`) | 1–3 per coin: metadata (`/coins/{id}`), venues (`/coins/{id}/markets`), 30-day volume (`/tickers/{id}/historical`, or **0** once 30 own daily snapshots exist) | Each part is committed separately with status and last-success time. An excluded category stops after the metadata call (1 call). Metadata is reused for 90 days |
| **Evaluation** (after every enriched coin; database only) | 0 | `UniverseRules` on stored evidence. Evidence counts only if verified in the current cycle; missing or stale evidence never verifies a coin and never admits one. A member is never removed for incomplete enrichment, but is shown `verified = false` |
| **Early stop** | saves calls | Once 30 members are verified and every higher-ranked candidate is decided, lower-ranked non-members are marked `NOT_NEEDED` |
| **Candle mapping** | 0 (Coinbase/Binance) | Verified members with fresh venues get exchange mappings |

**Expected calls:** discovery 2. Initial enrichment ≈ 100–120 (≈30 eligible × 3 + excluded categories × 1, then early stop), about 2.5–3 hours at 40/hour, with members appearing as they are verified. Later monthly cycles ≈ 40–45 (venues only, with cached metadata and own-snapshot volume). Daily snapshot 2. Total ≈ 120–180/month, far below 25k.

**Recovery:**
- **Restart mid-pass:** completed parts stay committed and are never re-requested. `provider_request_log` keeps the rolling-hour count across restarts.
- **402/429:** `provider_quota.blocked_until` is set from Retry-After (at least 1 hour for a 402 without one), and every job honours it. A pass stops cleanly without marking anything failed.
- **Other errors:** only that part is marked FAILED, with backoff (15 min doubling, up to 24 h) and retried alone.
- **Discovery failure:** no cycle is created, and the next tick retries when the budget allows.
- **Cycle lifecycle (V6):** a new discovery supersedes the open cycle (`SUPERSEDED`, `superseded_at`) in the same transaction, under a PostgreSQL advisory lock; a partial unique index allows only one `ENRICHING` cycle per provider. A superseded cycle is never marked `COMPLETE`.
- **Pause:** `ZENITH_INGESTION_PAUSED=true` (default) stops scheduled provider calls and feed polling; queued work stays as it is and continues when unpaused. `ZENITH_ANALYSIS_PAUSED` (default `false`) is independent: stored documents are analysed (database only) while ingestion is paused.

**Price-data status:** `priceDataStatus` in `GET /api/universe` is `AVAILABLE` when a member has an ACTIVE verified Coinbase/Binance mapping, else `UNAVAILABLE`. It is separate from eligibility: a verified member can have no price data, and later resolution (M2.3) can change it without touching membership. No mapping is ever invented.

**Provenance:** each snapshot keeps `circulating_supply_basis` (`REPORTED`/`DERIVED`), `fdv_basis`, `derivation` and `derived_at`; a row without a basis is stored as unknown (null), never as `REPORTED`. Cross-check annotations keep `cross_check_source_id` and `cross_check_at` (V6; earlier rows backfilled only where the note names CoinLore).

### 2.1.2 Daily candles (M2.3, V7)

- **Series:** every ACTIVE Coinbase/Binance mapping of a current member is a series (both exchanges when both are mapped). The first exchange in `zenith.providers.candles` with data is the coin's primary series for reads.
- **Backfill:** a new mapping fetches `zenith.candles.backfill-days` (default 365) once; `coin_provider_ref.candles_from` records how far back it was requested, so a market listed later is not re-requested for older days. Raising the setting fetches only the missing older range.
- **Daily job:** once per UTC day after 00:45 from the scheduler tick (respects the pause switch), fetching only days after the last stored one. A run with failed series is retried after an hour; other series are unaffected.
- **Validation:** only complete UTC days are stored; rows with missing fields, non-positive prices, negative volume or high/low not bounding open/close are rejected, never repaired. Stored days are never overwritten.
- **Cross-source check:** when both exchanges have a day and their closes differ by more than 2%, both candles become `DISAGREEMENT`.
- **Units:** prices and `volume_usd` (base volume × close) are in the market's `quote_asset` (USD or USDT), not converted. Provenance per row: `source_id`, `market_id`, `open_time`, `candle_kind = VENUE`, `retrieved_at`.
- **Cost:** Coinbase 300 days/request, Binance 1,000 days/request: the 365-day backfill for ~30 coins is under 100 requests, then about 1 request per series per day. No CoinPaprika quota is used.
- **No price data:** members without a mapping (e.g. GRAM, XMR) have no candles and `priceDataStatus = UNAVAILABLE`; nothing is substituted.

### 2.2 Tokenomics & on-chain

| Provider | Data | Access | Phase |
|---|---|---|---|
| **Own snapshots** (from CoinGecko) | Circulating/total/max supply history → inflation rate, FDV/mcap gap | Free | 2 (recording), 4 (analysis) |
| **DefiLlama** open API | TVL, fees, revenue, stablecoin supply by chain | Free | 4 |
| DefiLlama Pro / Tokenomist / Token Unlocks | Structured unlock & vesting schedules | ~$250–300/mo (DefiLlama Pro; sources conflict on whether unlocks are free) | Only if D2 chooses paid |
| **Curated unlock events** | Unlocks entered from official project docs, each with source URL | Free, manual (~30 assets) | 4 (D2 default) |
| CryptoQuant | Exchange in/outflows, netflow, whale ratios | Free Basic with API key, daily resolution (limits vary by source — verify) | 4 |
| Coin Metrics Community API | Active addresses, tx counts for major chains | Free, non-commercial (verify) | 4 |
| Glassnode, Dune, Nansen | Deep on-chain | Paid; Glassnode now sales-led | Later, if justified by ledger results |
| Block explorers (Etherscan etc.) | Top-holder concentration | Free tiers, per chain | 4+ for top assets only |

### 2.3 News & research

| Source | How | Stored |
|---|---|---|
| CoinDesk, Cointelegraph, Decrypt | Public RSS | Headline, summary, link, author, timestamps |
| The Block | RSS where offered; much content is paywalled | Headline + link only; never bypass paywalls |
| Crypto research publications (Messari, Galaxy Research, Kaiko, exchange research desks) | RSS / public posts | Headline, summary, link; full text only where freely published |
| Substack | `/feed` of chosen newsletters | Free post text for analysis; excerpt + link displayed |
| Official project announcements | Project blogs/RSS, GitHub releases, governance forums | Treated as `OFFICIAL` source type — facts about the project, but self-interested |
| Reddit | Official Data API, free personal tier (~100 QPM) | Posts/comments from chosen subreddits |
| YouTube | Data API v3 `playlistItems.list` (1 unit) on followed channels; 10k units/day | Title, description, publish date. No transcripts of others' videos. |
| X | Pay-per-use API | Excluded until a monthly spend cap is approved (D6) |
| CryptoPanic / Marketaux | News aggregator APIs with crypto tags | Optional, if RSS coverage proves thin |

### 2.4 LLMs

> **Superseded (current state):** the model list below is the original plan and is not what the code uses. Extraction is designed around a **local Ollama** model (docs/PHASE3_DESIGN.md §8, docs/M3.3B_BENCHMARK.md). `OllamaLlmClient` is a Spring bean only when `zenith.llm.provider=ollama` and `zenith.llm.ollama.model` is set (`OllamaLlmConfig`, opt-in); the default bean is `DisabledLlmClient` (`zenith.llm.provider=none`), so no LLM is called. No Claude or OpenAI client exists in the code, and no model is approved or configured yet.

- `claude-haiku-5-5`: claim/sentiment/entity extraction (high volume).
- `claude-sonnet-5-5`: research reports, devil's-advocate risk pass.
- OpenAI behind the same `LlmClient` interface (and embeddings, if semantic dedup is added). Local model optional.

### 2.5 Cost summary

| Phase | Data cost | Notes |
|---|---|---|
| 2 | $0 | CoinMarketCap Basic + Binance/Coinbase public data |
| 3 | $0 | RSS, Reddit free, YouTube free |
| 4 | $0 | Unlocks curated; free on-chain tiers |
| 5–6 | + LLM usage | Set a monthly cap (D5) |

---

## 3. Architecture decisions (retained, with crypto notes)

> **Current state (2026-12-03):** design intent. Not in the code today: ta4j, Apache Commons Math, Caffeine and Lightweight Charts (the candlestick chart is hand-built SVG, `frontend/src/components/CandleChart.tsx`), and no Claude or OpenAI client. The only scheduled job is the single 5-minute `MarketJobs` tick, which skips acquisition while `ZENITH_INGESTION_PAUSED=true` (the default) and still runs the database-only research analysis unless `ZENITH_ANALYSIS_PAUSED=true`.

| Decision | Chosen | Why |
|---|---|---|
| Service shape | Modular monolith | One developer, one user. |
| Database | PostgreSQL 16 | ~30–100 coins × daily rows is tiny. No Timescale, no vector DB. |
| Jobs | `@Scheduled` + `job_run` table | Daily job runs at **00:45 UTC** — CoinGecko's last completed UTC day is available ~00:35 UTC. Crypto trades 24/7, so the "day" is the UTC day, everywhere. |
| Cache | Caffeine | Redis deferred. |
| Live updates | Polling in MVP; SSE in Phase 5 for alerts | One-directional. |
| Indicators | ta4j | No hand-rolled RSI/MACD. |
| Statistics | Apache Commons Math | Bootstrap MC, EWMA/GARCH-lite. No Python. |
| Auth | Spring Security session + CSRF, single user, BCrypt | |
| Frontend | React + TS + Vite + Tailwind + TanStack Query + Lightweight Charts | |
| Secrets | Env vars, `.env.example` | |
| Money type | `numeric(38,18)` for prices/supply | Crypto needs both huge supplies (10¹² tokens) and tiny prices (10⁻⁸ USD). |

### 3.1 Component diagram

```mermaid
flowchart LR
  subgraph External
    CG[CoinGecko]
    EX[Exchange public candles]
    OC[DefiLlama · CryptoQuant · Coin Metrics]
    NS[RSS · Substack · Reddit · YouTube · project feeds]
    LLM[Claude · OpenAI · local]
  end

  subgraph Backend[Spring Boot modular monolith]
    ING[ingestion]
    MKT[market<br/>coins, candles, snapshots, global]
    TOK[tokenomics<br/>supply, unlocks]
    ONC[onchain]
    RES[research<br/>documents, events, claims, sources]
    ANA[analysis<br/>regime · technical · tokenomics · onchain · sentiment · risk]
    FC[forecast]
    STR[strategy<br/>scoring, ranking, reports]
    LED[ledger]
    PF[portfolio]
    ALR[alerts]
    API[REST API + security]
  end

  DB[(PostgreSQL)]
  UI[React dashboard]

  CG --> ING
  EX --> ING
  OC --> ING
  NS --> ING
  ING --> MKT & TOK & ONC & RES
  RES <--> LLM
  MKT & TOK & ONC & RES --> ANA
  MKT --> FC
  ANA & FC --> STR
  STR <--> LLM
  STR --> LED
  MKT --> LED & PF
  STR --> ALR
  LED & STR & PF & MKT --> API --> UI
  Backend --- DB
```

---

## 4. Provider architecture

One small interface per kind of data; one implementation per vendor; vendor chosen by config. No plugin framework.

```java
// market
interface MarketDataProvider {           // CoinPaprika (default, keyless); CoinMarketCap, CoinGecko optional — one active
  List<MarketRow> topByMarketCap(int limit);                  // universe candidates (+ tags, listing date, 30d volume when available)
  List<MarketRow> markets(Collection<String> coinIds);       // price, mcap, vol, rank, supply, FDV
  CoinDetails details(MarketRow row);                         // tags, contracts, 30d volume, venues; parts may be unavailable
}
interface CrossCheckProvider {           // CoinLore — annotations only
  List<CrossCheckRow> top(int limit);
  GlobalRow global();                                         // total mcap, dominance, stablecoin cap
}
interface CandleProvider {               // Coinbase then Binance by default; order in zenith.providers.candles
  Set<String> venueIds();                                     // this exchange's ids in aggregator venue lists
  Map<String, Market> usdMarkets();                           // base symbol → market (quote USD/USDT/USDC)
  List<DailyCandle> dailyCandles(Market m, LocalDate from, LocalDate to);
}
// tokenomics & on-chain
interface UnlockProvider   { List<UnlockEvent> upcoming(String coinId); }        // curated (MVP), DefiLlama Pro (later)
interface OnchainProvider  { Set<OnchainMetricType> supports(String coinId);
                             List<OnchainPoint> series(String coinId, OnchainMetricType m, LocalDate from); }
                             // DefiLlama (TVL, fees, revenue), CryptoQuant (flows), Coin Metrics (addresses)
// research
interface DocumentSource   { List<RawDocument> fetchSince(Instant since); }      // RSS, Reddit, YouTube, Substack
// AI and models
interface LlmClient        { <T> T structured(Prompt p, Class<T> schema); String text(Prompt p); }
interface ForecastModel    { String name(); String version();
                             Distribution forecast(Coin c, int horizonDays, List<DailyCandle> history); }
```

Rules every provider follows:
- Returns raw values plus `source`, `retrievedAt`, and the provider's own timestamp (`lastUpdated`).
- **Declares what it supports** (`supports()`), so absence of a metric is "not available", never zero.
- Respects its own rate limit (simple token bucket per provider) and retries with backoff on 429/5xx.
- Never shares a code path with another vendor's parsing — swapping vendors means adding a class + config line.

Coin identity: our `coin.id` is internal; `coin_provider_ref` maps it to each provider's id (CoinMarketCap `1`, Binance `BTCUSDT`, Coinbase `BTC-USD`, CoinGecko `bitcoin`). Tickers are not unique across crypto: exchange mappings are accepted only after the 2% price check (§2.1).

---

## 5. Information flow: source → recommendation

> **Current state (2026-12-03):** only steps 1-4 exist for documents (near-duplicates use SimHash, not MinHash), plus a manual, disabled-by-default step 5 that uses a local Ollama model and a FACT|ANNOUNCEMENT|ESTIMATE|FORECAST|OPINION schema (docs/PHASE3_DESIGN.md §8). Steps 6-12 are Phase 4-6 design; no Haiku or Sonnet call exists.

```
1. INGEST      Scheduled jobs pull market snapshots, candles, global, venues, on-chain, documents.
               Every row: source_id, provider timestamp, retrieved_at.
2. VALIDATE    price > 0; high ≥ max(open, close) ≥ min(open, close) ≥ low; date ≤ today;
               |close − CoinGecko close| / close < 2% when a second candle source exists
               (else flag DISAGREEMENT); supply never negative; circulating ≤ total ≤ max.
               Rejects logged in job_run, never silently dropped.
3. NORMALIZE   Provider ids → coin_id; canonical URLs; text cleaned.
4. DEDUP       URL hash → MinHash near-dup → event clustering (same coin(s), 48h, similar title).
               independent_origin_count per event; syndication counted once.
5. EXTRACT     Haiku, no tools, JSON schema: coins mentioned, claims {text, type FACT|ESTIMATE|
               OPINION|SPECULATION, direction, horizon, target?, evidence_span}, sentiment per coin,
               narrative tags. evidence_span must be a literal substring of the source.
6. ANALYZE     Deterministic modules → factor scores with evidence references.
7. FORECAST    Statistical model → return quantiles per horizon.
8. SCORE       Weighted composite + coverage + confidence; regime gate.
9. RISK GATE   Hard vetoes; Sonnet devil's-advocate lists counter-evidence from the bundle.
10. SYNTHESIZE Sonnet writes thesis/scenarios from the evidence bundle only; every factual
               sentence cites evidence ids; validator rejects unknown ids and numbers absent
               from the bundle.
11. PUBLISH    Recommendation stored. Actionable ones write an immutable ledger row with
               model versions and a data-snapshot hash.
12. EVALUATE   Daily job scores open predictions against new daily candles.
```

Prompt-injection defences (unchanged): external text only in a delimited untrusted-data block; extraction has no tools and a fixed schema; literal-span check; synthesis never sees raw external text; LLM output never triggers alerts or actions directly.

---

## 6. Analytical modules

Numbers from code; words from the LLM.

| Module | Computes (deterministic) | LLM role |
|---|---|---|
| **Market regime** | BTC & ETH trend (price vs 50/200 SMA, 200 SMA slope); BTC dominance level & 30d change; altcoin breadth (% of universe above 50 SMA); total mcap trend; stablecoin supply trend (liquidity proxy); regime label `RISK_ON / NEUTRAL / RISK_OFF` | None |
| **Market** | Mcap trend, relative strength vs BTC and vs universe (30/90d), volume anomaly (z-score vs 30d), volume/mcap ratio, rank changes | None |
| **Technical** | ta4j: SMA 20/50/200, EMA 12/26, RSI 14, MACD, Bollinger 20/2, ATR 14, realized vol (30d), swing-point support/resistance, breakout = close above 20d high with volume z > 1.5 | None |
| **Tokenomics** | Circulating/max ratio, FDV/mcap, annualized supply inflation (from our snapshots), unlocks in next 30/90/180d as % of circulating, top-holder concentration (where available) | Phase 4: extract unlock dates from official docs into *proposed* `unlock_event`s that you confirm |
| **On-chain** | Exchange netflow z-score, whale-ratio trend, active-address trend, TVL & fee/revenue trend, price-to-fees | None. Metrics absent → coverage 0, never imputed |
| **Sentiment** | Credibility- and independence-weighted claim sentiment; 7d vs 30d change; attention z-score; narrative clusters (tag counts over time); **hype flag** = attention z > 3 + mostly low-credibility sources + no FACT claims | Per-document sentiment + narrative tags |
| **Risk** | Vol percentile, max drawdown (90/365d), liquidity (avg daily $ volume), exchange concentration (HHI of venue volumes; share on low-trust venues), wash-trade proxy (volume/mcap > universe p95 with flat price), unlock exposure, correlation to BTC and to your portfolio, regulatory flags (from FACT claims tagged `REGULATORY`), protocol-risk flags (exploits/depegs from FACT claims + official sources only) | Devil's-advocate pass from the evidence bundle |
| **Strategist** | Composite, ranking, assessment, horizon, entry/target/invalidation | Thesis, bull/base/bear narrative, counterarguments |

---

## 7. Minimum viable asset universe

**Rule-based, not hand-picked**, and versioned in `universe_membership` so past results aren't distorted by coins that later died (survivorship bias).

Eligible if all hold at monthly review:
1. CoinGecko rank ≤ 60 by market cap.
2. 30-day average daily volume ≥ $20M.
3. ≥ 365 days of price history.
4. Traded on ≥ 3 CoinGecko venues with high trust score.
5. **Excluded:** stablecoins, wrapped/bridged tokens, liquid-staking/restaking derivatives, tokenized stocks/commodities.

Then take the top **30** eligible by market cap. BTC and ETH are always included.

- Stablecoins (USDT, USDC, …) are tracked as **market context only** (stablecoin supply = liquidity signal), never ranked as opportunities.
- Expect the result to be roughly: BTC, ETH, the large L1s/L2s, a few DeFi blue chips, and some large memecoins. Memecoins get the `MEME` category weight profile (tokenomics/on-chain weights drop to 0, risk weight rises) rather than being excluded — so the system can say "Avoid" with reasons.
- 30 coins keeps CoinGecko Demo usage under 25% of quota and curated unlock data manageable.

---

## 8. Database schema (crypto)

PostgreSQL 16, Flyway, `snake_case`, `timestamptz` (UTC), `numeric(38,18)` for prices and supplies, `date` for UTC candle days.

### 8.1 Reference & provenance
```
source            (id, name, type NEWS|RESEARCH|CREATOR|COMMUNITY|OFFICIAL|DATA_PROVIDER,
                   base_url, credibility_prior, terms_notes)
coin              (id, symbol, name, chain_native bool, genesis_date, is_stablecoin bool,
                   status ACTIVE|DELISTED, created_at)
coin_provider_ref (coin_id, provider, external_id)                 PK(coin_id, provider)
category          (id, name, profile MAJOR|PLATFORM|DEFI|INFRA|MEME|OTHER)
coin_category     (coin_id, category_id, source_id, retrieved_at)
universe_membership (coin_id, valid_from, valid_to null, rule_version, reason)
```

### 8.2 Market

> **Current state:** `daily_candle.volume_usd` holds base volume x close in the market's quote asset, which is USDT for Binance (`CandleStore.save`); the API calls it `volumeQuote`. `usd_php_rate` and `market_snapshot.price_php` exist (V1) but nothing reads or writes them. Migrations are frozen, so the name stays.

```
daily_candle      (coin_id, day, open null, high null, low null, close, volume_usd,
                   source_id, retrieved_at, quality FULL|CLOSE_ONLY|DISAGREEMENT)
                   PK(coin_id, day, source_id)
market_snapshot   (coin_id, captured_at, price_usd, price_php, market_cap_usd, fdv_usd,
                   volume_24h_usd, rank, circulating_supply, total_supply, max_supply null,
                   provider_updated_at, source_id, retrieved_at)
global_snapshot   (captured_at, total_mcap_usd, total_volume_usd, btc_dominance, eth_dominance,
                   stablecoin_mcap_usd, source_id, retrieved_at)
exchange_volume   (coin_id, captured_at, exchange, pair, volume_usd, trust_score, source_id)
usd_php_rate      (day, rate, source_id, retrieved_at)
```

### 8.3 Tokenomics & on-chain
```
unlock_event      (id, coin_id, unlock_at, amount_tokens, pct_of_circulating, recipient_type
                   TEAM|INVESTORS|ECOSYSTEM|OTHER, source_id, source_url,
                   status PROPOSED|CONFIRMED|SUPERSEDED, superseded_by null)
holder_concentration (coin_id, captured_at, chain, top10_pct, top100_pct, source_id)
onchain_metric    (coin_id, day, metric EXCHANGE_NETFLOW|EXCHANGE_INFLOW|EXCHANGE_OUTFLOW|
                   WHALE_RATIO|ACTIVE_ADDRESSES|TX_COUNT|TVL|FEES|REVENUE, value,
                   source_id, retrieved_at)                         PK(coin_id, day, metric, source_id)
```

### 8.4 Research

> **Superseded (current state):** the implemented research schema is V8 and V12-V15 (docs/PHASE3_DESIGN.md §3, §8.1, §8.2). There is no `creator` table, no `document.body`, `minhash` or `creator_id`, and no `document_coin.relevance`; `claim` has `claim_type` FACT|ANNOUNCEMENT|ESTIMATE|FORECAST|OPINION, not SPECULATION.

```
creator           (id, source_id, handle, platform, specialty, discloses_holdings,
                   conflict_notes, verifiability VERIFIABLE|VAGUE|UNKNOWN)
document          (id, source_id, creator_id null, url, canonical_url_hash UNIQUE, title,
                   excerpt, body null, author, published_at, retrieved_at, minhash,
                   event_id null, origin_document_id null)
event             (id, title, first_seen_at, independent_origin_count,
                   status CONFIRMED|UNCONFIRMED|CONFLICTING, tags[])
document_coin     (document_id, coin_id, relevance)
claim             (id, document_id, coin_id, text, claim_type FACT|ESTIMATE|OPINION|SPECULATION,
                   direction UP|DOWN|NEUTRAL, horizon_days null, target_low null, target_high null,
                   evidence_span, sentiment, tags[], extractor_model, extractor_version, created_at)
```

### 8.5 Analysis & recommendations
```
analysis_run      (id, coin_id, started_at, data_as_of, code_version, weights_version,
                   input_snapshot jsonb, input_snapshot_hash)
regime_snapshot   (day, label RISK_ON|NEUTRAL|RISK_OFF, features jsonb, code_version)
factor_score      (run_id, factor, score null, coverage, evidence jsonb)
forecast          (id, run_id, model_name, model_version, horizon_days,
                   p05, p10, p25, p50, p75, p90, p95, params jsonb)
recommendation    (id, run_id, coin_id, price_at, price_usd, composite_score, confidence,
                   assessment, horizon_class SHORT|SWING|MEDIUM|LONG, entry_low, entry_high,
                   target_low, target_high, invalidation, upside_pct, downside_pct, risk_class,
                   vetoed, veto_reasons[], thesis_md, bull_md, bear_md, counterarguments_md,
                   llm_model, created_at)
scenario          (recommendation_id, kind BULL|BASE|BEAR, price_low, price_high,
                   timeframe_days, forecast_id, assumptions_md, catalysts_md, invalidation_md)
scoring_weights   (version, profile, weights jsonb, created_at)      -- append-only
```

### 8.6 Ledger (append-only — foundational)
```
prediction        (id, created_at, origin SYSTEM|CREATOR, recommendation_id null, claim_id null,
                   coin_id, direction, horizon_days, entry_price, entry_low, entry_high,
                   target_low, target_high, invalidation_price, forecast_quantiles jsonb,
                   model_versions jsonb, data_snapshot_hash, mode PAPER|REAL, content_hash)
prediction_outcome(prediction_id, evaluated_at, exit_day, exit_price, return_pct,
                   max_adverse_excursion_pct, max_favorable_excursion_pct,
                   result TARGET_HIT|INVALIDATED|AMBIGUOUS|EXPIRED_UP|EXPIRED_DOWN|EXPIRED_FLAT,
                   quantile_rank, evaluator_version)
credibility_score (subject_type SOURCE|CREATOR|MODEL|FACTOR, subject_id, window, n,
                   hit_rate, brier, avg_return, ci_low, ci_high, computed_at)
```
- `prediction` and `prediction_outcome`: trigger rejects `UPDATE`/`DELETE`; the app's DB role has only `INSERT, SELECT`. A correction is a new outcome row with a higher `evaluator_version`, never an edit.
- `AMBIGUOUS`: the first daily candle whose range contains **both** the target and the invalidation price — daily data can't say which came first. Reported as its own bucket; not counted as a win.

### 8.7 Users, portfolio, alerts, ops
```
app_user          (id, username, password_hash, created_at)
user_profile      (user_id, capital_usd, risk_tolerance, objectives, horizons[],
                   report_currency USD|PHP, max_position_pct)
portfolio         (id, user_id, name, mode REAL|PAPER)
trade             (id, portfolio_id, coin_id, side BUY|SELL, qty, price_usd, fee_usd, executed_at, note)
alert_rule        (id, user_id, type, params jsonb, min_interval, enabled)
alert_event       (id, rule_id, fired_at, payload jsonb, delivered_at)
job_run           (id, job_name, started_at, finished_at, status, items_ok, items_rejected, error)
```

### 8.8 Relationships
```
coin 1─* coin_provider_ref, daily_candle, market_snapshot, exchange_volume, unlock_event, onchain_metric
coin *─* category (coin_category);  coin 1─* universe_membership
source 1─* document *─0..1 event;  document 1─* claim *─1 coin;  creator *─1 source
analysis_run 1─* factor_score, forecast;  analysis_run 1─1 recommendation 1─3 scenario
recommendation 0..1─1 prediction;  claim 0..1─1 prediction (creator predictions)
prediction 1─* prediction_outcome
app_user 1─1 user_profile, 1─* portfolio 1─* trade, 1─* alert_rule 1─* alert_event
```

---

## 9. Scoring methodology (crypto v2)

### 9.1 Factors
Each returns `score ∈ [0,100]` (50 neutral) and `coverage ∈ [0,1]`. Scores are cross-sectional percentiles within the current universe unless noted.

| Factor | Inputs |
|---|---|
| Market structure | Relative strength vs BTC (30/90d), mcap trend, rank change, volume trend, volume anomaly direction |
| Technical | Trend (vs 50/200 SMA), momentum (RSI, MACD state, 30/90d return), breakout/breakdown, distance to support/resistance in ATRs |
| Tokenomics | Supply inflation (lower better), FDV/mcap (lower better), unlocks next 90d % circulating, holder concentration |
| On-chain activity | Netflow (outflows = accumulation), active-address & fee/revenue trend, TVL trend, price-to-fees vs peers |
| News & catalysts | Net direction of confirmed events (by independent origins), upcoming known catalysts (upgrades, listings, governance votes, unlocks negative) |
| Sentiment | Credibility-weighted sentiment, 7d vs 30d change; hype flag subtracts |
| Risk (inverted) | Vol percentile, drawdown, liquidity, venue concentration, wash-trade proxy, correlation to portfolio |
| Source reliability | Independent-origin count and source/creator credibility behind the evidence |

### 9.2 Weight profiles (by category, configurable, versioned)

| Factor | MAJOR (BTC, ETH) | PLATFORM (L1/L2) | DEFI | MEME | OTHER |
|---|---:|---:|---:|---:|---:|
| Market structure | 15 | 15 | 15 | 15 | 15 |
| Technical | 20 | 15 | 15 | 20 | 15 |
| Tokenomics | 5 | 15 | 15 | 0 | 15 |
| On-chain activity | 15 | 15 | 15 | 0 | 10 |
| News & catalysts | 10 | 10 | 10 | 10 | 10 |
| Sentiment | 10 | 10 | 10 | 15 | 10 |
| Risk (inverted) | 15 | 15 | 15 | 30 | 20 |
| Source reliability | 10 | 5 | 5 | 10 | 5 |

### 9.3 Composite, coverage, confidence
```
composite = Σ w_f·score_f over factors with coverage ≥ 0.5, weights renormalized
coverage  = Σ w_f·coverage_f            (on original weights)
HIGH      coverage ≥ 0.8 AND ≥ 2 independent confirming origins AND factor agreement ≥ 0.6
MED       coverage ≥ 0.6
LOW       otherwise
coverage < 0.5 → "Insufficient evidence"
```
Until on-chain/tokenomics data lands (Phase 4), most coins will cap at MED — intended.

### 9.4 Market-regime gate
Crypto assets are highly correlated with BTC, so asset-level scores must respect the market.
- `RISK_OFF` (BTC below a falling 200-day SMA *and* altcoin breadth < 30%): non-BTC assessments capped at **Watchlist** for SHORT/SWING horizons; LONG horizon allowed but entry zone must be ≥ 1 ATR below current price.
- `RISK_ON`: no cap. `NEUTRAL`: confidence capped at MED for SHORT horizon.

### 9.5 Hard vetoes → "Avoid / High Risk"
- Liquidity: 30d avg volume < $20M (universe rule should prevent this; it's a guard).
- Wash-trade proxy: volume/mcap > universe p95 with < 2% price range, or > 50% of volume on low-trust venues.
- Venue concentration: one exchange > 60% of volume.
- Unlock > 5% of circulating within the horizon.
- Hype flag active.
- Active exploit/depeg (FACT claim, ≥ 2 independent origins or an `OFFICIAL` source) in the last 14 days.
- Position would push portfolio concentration above `max_position_pct` (Phase 5).

### 9.6 Assessments
| Assessment | Rule |
|---|---|
| Strong Opportunity | composite ≥ 75, HIGH, no veto, regime allows, forecast p50 > 0 |
| Potential Opportunity | composite ≥ 65, ≥ MED, no veto, regime allows |
| Wait for Better Entry | composite ≥ 65 but price above entry zone, or regime cap applies |
| Watchlist | composite 55–65 |
| Hold / Monitor | held coins with composite 40–65 |
| Avoid / High Risk | veto, or composite < 40 |
| Insufficient evidence | coverage < 0.5 |

Empty top list → **"No sufficiently attractive opportunities today."**

### 9.7 Horizons, entries, exits
| Horizon | Days | Chosen when |
|---|---|---|
| SHORT | 1–7 | Technical breakout dominates, regime RISK_ON |
| SWING | 7–28 | Technical + sentiment/catalyst within 4 weeks |
| MEDIUM | 30–180 | Catalyst (upgrade, unlock passing, adoption trend) or tokenomics/on-chain dominates |
| LONG | 180–1825 | MAJOR/PLATFORM with strong on-chain + tokenomics; never MEME |

- Entry zone: nearest support → current price, widened by 0.5 × ATR.
- Invalidation: support − 1 × ATR, or the thesis-breaking event (e.g. unlock confirmed larger, exploit).
- Targets: forecast p75–p90 for the horizon, capped at next major resistance.
- Upside/downside shown as forecast p90/p10 returns — labelled *statistical estimate*.
- No intraday horizon. Daily UTC candles only.

### 9.8 Forecasting
- v1: block-bootstrap Monte Carlo of daily log-returns (10k paths, block length 5), quantiles per horizon. Bear ≈ p10–p25, base ≈ p25–p75, bull ≈ p75–p90.
- v2 (Phase 4): EWMA/GARCH(1,1) volatility scaling; BTC-beta conditional model (alt return = β·BTC path + residual bootstrap) so alt scenarios move with the market.
- Each model is versioned and tracked separately in the ledger; quantile coverage reveals which is calibrated.
- With only 365 days of history (D1 not resolved), forecasts carry a `SHORT_HISTORY` flag and confidence caps at MED.

---

## 10. Prediction ledger & evaluation

- A prediction is written **at recommendation publish time**, with entry, targets, invalidation, horizon, forecast quantiles, all model versions, and `data_snapshot_hash` (SHA-256 of the `analysis_run.input_snapshot`).
- Daily evaluator (after the 00:45 UTC ingest) walks each open prediction's new candles:
  - only target touched → `TARGET_HIT`; only invalidation → `INVALIDATED`; both in the same candle → `AMBIGUOUS`; horizon ends → `EXPIRED_UP/DOWN/FLAT` (± 1 × daily vol band).
  - Tracks max adverse and favorable excursion using lows/highs; if the candle is `CLOSE_ONLY`, uses closes and marks the outcome lower-quality.
- Metrics: directional accuracy, target-hit rate, ambiguous rate, avg/median return, MAE, quantile coverage (p10–p90 should contain ~80%), Brier score for any stated probabilities — sliced by horizon, category, model, factor, source, creator, regime; always with *n* and confidence intervals.
- Benchmarks: hold BTC over the same window; random entry on the same coin.
- Paper and real kept separate (`mode`).
- Backtests (Phase 6) replay with `data_as_of` cut-offs on `retrieved_at`/`published_at` to avoid look-ahead; universe taken from `universe_membership` as of that date.

---

## 11. Portfolio & reporting currency

- Holdings derived from `trade` rows (FIFO lots).
- Values stored in USD; PHP shown via `usd_php_rate` (CoinGecko exchange rates) for the valuation day.
- Analytics: allocation by coin/category, unrealized P&L, BTC beta, correlation matrix (1y daily), portfolio volatility, HHI concentration, unlock exposure across holdings, conflicts (holding a coin currently rated Avoid).

---

## 12. Limitations

1. Crypto is driven by liquidity cycles and BTC; most single-coin signals are dominated by market beta. The regime gate exists because of this.
2. Daily candles hide intraday wicks and liquidation cascades; stop levels in practice can fill far worse.
3. Volume data includes wash trading on many venues; CoinGecko trust scores reduce but don't remove it.
4. Supply data differs between providers and changes with re-classification; we store the provider and timestamp of every value.
5. Unlock schedules change; projects revise vesting. `unlock_event` is versioned via `SUPERSEDED`.
6. On-chain "exchange flow" depends on the provider's wallet labelling — opaque and imperfect.
7. Crypto social sentiment is heavily manipulated (paid promotion, bots). Popularity is never evidence; credibility comes only from the ledger.
8. 365 days of history (Demo) covers at most one regime — forecasts will be poorly calibrated until D1 is resolved.
9. Small samples: early ledger metrics are noise; the UI shows *n* and intervals.
10. Paper results overstate real results (fees, slippage, spreads, taxes).

---

## 13. Roadmap & milestones

Each phase ends with your approval before the next begins.

| Phase | Milestones | Done when |
|---|---|---|
| **1 — Architecture** | This document | Approved, D1–D8 decided |
| **2 — Data foundation** | **M2.1** scaffold, Docker Postgres, Flyway V1 (reference + market tables), single-user auth. **M2.2** CoinGecko provider: markets, global, categories, tickers, history; universe builder + `universe_membership`. **M2.3** Candle provider(s) per D1, validation, 365d/multi-year backfill, daily 00:45 UTC job, `job_run`. **M2.4** UI: login, universe table (price, mcap, rank, FDV, supply, data timestamp, stale badge), coin page with candlestick chart + global dominance panel | Charts correct vs CoinGecko/exchange for 5 random days × 3 coins; snapshots recording daily; tests (Testcontainers + WireMock) green; no secrets in repo/logs |
| **3 — Research intelligence** (*Current state: docs/PHASE3_DESIGN.md §10 supersedes this cell. There M3.2 is dedup, events and coin matching; Reddit/YouTube are optional and not implemented; M3.3 is split into M3.3a/b/c; M3.4 is credibility, narratives and Intelligence UI. Original text follows.*) | **M3.1** RSS/Substack/project-feed sources, documents, dedup, events. **M3.2** Reddit + YouTube metadata. **M3.3** LLM client, claim/sentiment extraction with schema + span validation, injection tests. **M3.4** Source/creator registry, credibility priors, Intelligence feed UI | Syndicated stories collapse to one event; extraction rejects fabricated spans; feed shows source + timestamps |
| **4 — Analysis** | **M4.1** Market regime + market module. **M4.2** Technical (ta4j). **M4.3** Tokenomics + unlocks (per D2). **M4.4** On-chain providers (DefiLlama, CryptoQuant, Coin Metrics per D3). **M4.5** Risk module. **M4.6** Forecast models v1/v2 | Each module unit-tested against hand-computed fixtures; indicator values match a reference (e.g. TradingView) within rounding |
| **5 — Investment intelligence** | **M5.1** Scoring, weights, gate, vetoes, assessments, rankings UI. **M5.2** Sonnet reports with citation validator, scenarios. **M5.3** Ledger + daily evaluator + performance dashboard. **M5.4** Portfolio + PHP. **M5.5** Alerts (SSE) | Every recommendation cites evidence ids; ledger tables reject UPDATE/DELETE; "no opportunities" state renders |
| **6 — Advanced** | **M6.1** Backtesting with point-in-time data. **M6.2** Creator prediction ledger + credibility from outcomes. **M6.3** AI Analyst chat via tool-use over our read APIs. **M6.4** Hardening: security review, logging/metrics, Docker deploy, docs | Backtest reproducible from a commit + data snapshot; creator scores show *n* and CI |

---

## 14. Decisions

**Approved 2026-11-28: all recommendations below.** D5's cap amount is still to be set before Phase 3 (first LLM use).

| # | Decision | Options | Recommendation |
|---|---|---|---|
| D1 | Daily OHLC history source — **superseded 2026-11-29: Coinbase primary, Binance fallback, order configurable (§2.1)** | (a) CoinGecko Demo only: 365 days, true daily OHLC only for last ~30 days; (b) + Coinbase/Kraken public candles: free, multi-year true OHLC, single venue; (c) CoinGecko paid ~$35/mo: full history + `/ohlc/range` | **(b)** now; (c) only if exchange candles prove insufficient |
| D2 | Token-unlock data | (a) Curated manually from official docs with LLM-assisted *proposals* you confirm; (b) DefiLlama Pro / Tokenomist ~$250–300/mo | **(a)** for a 30-coin universe |
| D3 | On-chain sources for Phase 4 | DefiLlama (free), CryptoQuant Basic (free, verify terms), Coin Metrics Community (free, non-commercial) | Approve all three; no paid on-chain until the ledger shows on-chain factors add value |
| D4 | Universe rule | Top 30 by mcap after filters in §7 | Approve, or change N / volume floor |
| D5 | Monthly LLM spend cap | e.g. $20 / $50 / $100 | Set a hard cap; jobs stop extracting when hit |
| D6 | X API | Exclude, or allow with cap | Exclude until Phase 6 |
| D7 | Reporting currencies | USD + PHP | Keep both |
| D8 | Deployment target | Local machine only vs a small VPS | Local through Phase 5 |

---

## 15. Project structure

**Current state (V15).** Packages that exist under `backend/src/main/java/com/zenith/`: `api` (Auth, Universe, Research, Extraction controllers), `security`, `market`, `ingestion/jobs`, `ingestion/provider` (`coingecko`, `coinlore`, `coinmarketcap`, `coinpaprika`, `exchange`, plus `PacedHttp`, `RequestBudget`, `HttpTimeoutConfig`), `ingestion/research` (`FeedFetcher`, `FeedParser`), `research` (matcher, dedup, `ResearchService`) with `research/extraction` (prompt, validator, service, store, relevance gate), and `llm` (`LlmClient`, `DisabledLlmClient`, `OllamaLlmClient`, `LlmUnavailableException`). Frontend pages: `UniversePage`, `CoinPage`, `IntelligencePage`, `LoginPage`. Migrations: V1–V15. Not present: `common/`, `tokenomics/`, `onchain/`, `analysis/`, `forecast/`, `strategy/`, `ledger/`, `portfolio/`, `alerts/`, `ingestion/validation/`, `llm/anthropic|openai|prompts` (prompts live in `src/main/resources/prompts/`), frontend `lib/`, and the Opportunities, Ledger, Portfolio and Settings pages. The tree below is the **original rev 2 plan** (target layout, not the current state).

```
zenith-predictor/
├── docker-compose.yml              # postgres 16 (backend/frontend containers in Phase 6)
├── .env.example                    # COINGECKO_API_KEY, DB_*, ZENITH_ADMIN_*, ANTHROPIC_API_KEY, ...
├── docs/ARCHITECTURE.md
├── backend/                        # Java 21, Spring Boot 3.x, Gradle Kotlin DSL
│   └── src/main/java/com/zenith/
│       ├── ZenithApplication.java
│       ├── common/                 # config properties, clock (UTC), errors, rate limiter
│       ├── security/               # SecurityConfig, AppUser, login
│       ├── market/                 # Coin, Category, DailyCandle, MarketSnapshot, GlobalSnapshot,
│       │                           # ExchangeVolume, UniverseMembership, UniverseService
│       ├── tokenomics/             # UnlockEvent, HolderConcentration, supply calculations
│       ├── onchain/                # OnchainMetric
│       ├── ingestion/
│       │   ├── provider/           # MarketDataProvider, CandleProvider, UnlockProvider, OnchainProvider
│       │   │   ├── coingecko/
│       │   │   ├── exchange/       # coinbase/, kraken/ (per D1)
│       │   │   ├── defillama/      # Phase 4
│       │   │   └── cryptoquant/    # Phase 4
│       │   ├── research/           # DocumentSource: rss/, reddit/, youtube/
│       │   ├── validation/         # candle + snapshot validators
│       │   └── jobs/               # scheduled jobs, JobRun
│       ├── research/               # Source, Creator, Document, Event, Claim, dedup, extraction
│       ├── llm/                    # LlmClient, anthropic/, openai/, prompts/, validators
│       ├── analysis/               # regime/, market/, technical/, tokenomics/, onchain/, sentiment/, risk/
│       ├── forecast/               # ForecastModel, bootstrap/, garch/
│       ├── strategy/               # scoring, weights, gate, vetoes, recommendation, scenarios, reports
│       ├── ledger/                 # Prediction, Outcome, evaluator, credibility (append-only)
│       ├── portfolio/              # Phase 5
│       ├── alerts/                 # Phase 5
│       └── api/                    # REST controllers + DTOs
│   └── src/main/resources/
│       ├── application.yml
│       └── db/migration/           # V1__reference_market.sql, V2__research.sql, ...
│   └── src/test/java/com/zenith/   # unit + Testcontainers + WireMock fixtures
└── frontend/                       # React + TS + Vite + Tailwind
    └── src/
        ├── api/                    # typed client + TanStack Query hooks
        ├── pages/                  # Overview, Opportunities, Coin, Intelligence, Ledger, Portfolio, Settings
        ├── components/             # charts/, tables/, evidence/
        └── lib/
```

Packages by feature, not by layer. `tokenomics` and `onchain` are separate from `market` because their data arrives from different providers on different schedules and is optional per coin.

---

## Sources (checked 2026-11-28)

- CoinGecko pricing: https://www.coingecko.com/en/api/pricing
- CoinGecko rate limits: https://docs.coingecko.com/docs/errors-and-rate-limits
- CoinGecko OHLC (Demo, 365-day limit, granularity): https://docs.coingecko.com/demo/reference/coins-id-ohlc
- CoinGecko market chart: https://docs.coingecko.com/demo/reference/coins-id-market-chart
- CoinGecko tickers: https://docs.coingecko.com/demo/reference/coins-id-tickers
- CoinGecko endpoint overview: https://docs.coingecko.com/reference/endpoint-overview
- DefiLlama Pro API / pricing: https://defillama.com/pro-api , https://defillama.com/subscription
- CryptoQuant pricing / API: https://cryptoquant.com/pricing , https://www.cryptoquant.com/apis
- Glassnode pricing: https://studio.glassnode.com/pricing
- YouTube Data API quota: https://developers.google.com/youtube/v3/determine_quota_cost
- X API pricing: https://docs.x.com/x-api/getting-started/pricing.md
- Reddit API pricing (third-party): https://data365.co/blog/reddit-api-pricing

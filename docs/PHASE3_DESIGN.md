# Phase 3 design: Research Intelligence Foundation

Status: **approved with defaults on 2026-11-29.** M3.1 implemented (V8) and audited (V9): feeds, documents, sightings, canonical-URL dedup, polling, API, Intelligence list. The audit found that several default sources' terms forbid automated collection: terms are now enforced per source (`source.terms_status`; see README), so the §5 table's "Default" column is superseded. Every research read goes through the V10 `research_document` view, which excludes PROHIBITED sources; later stages must do the same. The 735 documents collected from them before the audit were deleted by V11 (approved 2026-11-29, guarded by exact counts, no copy kept). M3.2 implemented (V12): SimHash near-duplicates, coin matching, events, `/events` and coin News; see §6–7 notes. M3.3 detailed design approved 2026-11-29 (§8.1). M3.3a implemented (V13): schema, provider-neutral `LlmClient` (disabled until M3.3b), prompt v1 + JSON schema, deterministic validator (also refuses evidence that is an instruction aimed at the model), extraction queue with retry/backoff and quarantine re-check, API, 30-document synthetic set. M3.3a.1 (V14) fixed the M3.3a audit findings, see §8.2. M3.3b implemented (V15; Ollama adapter, benchmark harness, re-validation; committed on branch `m3.3b-gate2`, see docs/ARCHITECTURE.md *Current state*); AI extraction stays disabled and manual. M3.3c (scheduler switch, sentiment read models, UI) and M3.4 are not started.

**Decisions:** R1 local Ollama · R2 add jsoup · R3 proposed default feeds · R4 all optional sources off ·
R5 keep feed-provided text indefinitely (personal use, small volume; lets spans be re-verified after re-extraction),
revisit if storage or terms require it. It refines the Phase 1 sketch in
ARCHITECTURE.md §2.3, §5 (steps 3–5) and §8.4 against what Phase 2 actually built.

## 0. Summary

- **Deterministic first.** Ingestion, deduplication, event clustering, coin matching and source credibility need no AI.
  They ship in M3.1–M3.2 and are useful on their own.
- **AI only interprets text Zenith already holds:** claim extraction, sentiment and narrative tags (M3.3–M3.4). Every
  output must quote a verbatim span of the stored document, or it is rejected.
- **₱0/month:** keyless RSS/Atom feeds plus GDELT for news, and a **local model via Ollama** for AI (already installed
  on this machine; RTX 4050 6 GB). Paid or data-sharing LLMs stay optional behind one interface (decision R1).
- **One new dependency proposed:** jsoup (HTML to text, URL handling). Feed parsing uses the JDK's built-in StAX.
- **Reddit is out of the default set:** it now needs an approved OAuth app, so it isn't keyless. X stays excluded (D6).

## 1. What Phase 2 gives us to build on

| Existing piece | Reused for |
|---|---|
| `source` table (`type` already allows NEWS, RESEARCH, CREATOR, COMMUNITY, OFFICIAL; `credibility_prior`, `terms_notes`) | Publisher identity, credibility prior and licence notes for every research source |
| `coin`, `coin_provider_ref`, `coin_contract`, `coin_category`, `universe_membership` | The coin dictionary for matching (names, symbols, contract addresses), scoped to current members |
| `PacedHttp`, `ProviderUnavailableException` (Retry-After aware) | Polite polling, one paced client per host |
| `job_run`, `JobRuns` (application clock), `MarketJobs` tick + `ZENITH_INGESTION_PAUSED` | Research jobs run from the same tick and the same pause switch |
| Staged-ingestion pattern (`asset_enrichment`: per-part status, retry with backoff, resumable) | The extraction queue: per-document status, retryable individually |
| Provenance conventions (`retrieved_at`, provider timestamps, basis columns, never overwrite) | Same rules for documents, claims and AI output |
| Identity rule "ambiguous → review, never auto-link" | Same rule for coin matching |

**Phase 1 sketch items this design changes:**
- Reddit is now approval-gated, so it's optional.
- YouTube moves to the keyless channel feed instead of a Data API key.
- The LLM default moves from Claude Haiku to a local model to meet ₱0.
- MinHash is replaced by SimHash (same purpose, no dependency, one `bigint` column).

## 2. Architecture and data flow

All of this stays inside the Spring Boot monolith: two new feature packages and one new client package.

```
ingestion/research/        FeedClient (RSS 2.0 + Atom via StAX), GdeltClient          — fetch only
research/                  FeedStore, DocumentStore, UrlCanonicalizer, Fingerprint (SimHash),
                           EventClusterer, CoinMatcher, CredibilityService,
                           ExtractionService, ClaimValidator, ResearchService (tick)    — logic + SQL
llm/                       LlmClient interface, ollama/OllamaClient, prompts/, JsonSchemaCheck
api/ResearchController     read APIs + manual run endpoints
```

```
 feeds (RSS/Atom, GDELT, YouTube feed, GitHub releases, Discourse)
   │ 1 POLL        conditional GET (ETag / If-Modified-Since), PacedHttp per host, feed health recorded
   ▼
 2 NORMALIZE       canonical URL, plain text (jsoup), published_at (provider or retrieved_at, labelled)
   ▼
 3 DEDUP           canonical-URL hash → GUID → SimHash near-duplicate (72 h) → syndication kept as "seen in"
   ▼
 4 MATCH COINS     dictionary of current members: names, aliases, cashtags, contracts, official feeds
   ▼
 5 CLUSTER         events: shared coins + similar titles within 48 h; independent-origin count
   ▼
 6 EXTRACT (AI)    queue → local LLM, no tools, fixed JSON schema, untrusted-text block
   ▼
 7 VALIDATE        schema, verbatim span check, coin ∈ candidates, numbers ∈ span, taxonomy keys
   ▼
 8 STORE           claims, sentiment, narratives — each tied to document, span offsets, extraction run
   ▼
 9 READ            API + Intelligence UI; credibility and corroboration computed at read time
```

Steps 1–5 and 9 are deterministic and run without AI. Step 6 runs only when an LLM is configured and reachable. If
it isn't, documents wait as `PENDING`, nothing is dropped, and nothing is guessed.

**Scheduling:**
- Research gets its own step in the existing 5-minute tick: `research.tick()`, skipped while paused.
- Each feed has its own poll interval (default 30 min; official, GitHub and regulator feeds 6 h).
- *Planned for M3.3c, not implemented:* extraction drains the queue in small batches (default 20 documents per tick). Today no scheduled step calls the model: extraction runs only through `POST /api/research/extract?limit=` (default 10, max 100) and `POST /api/research/documents/{id}/extract`.

## 3. Data model (V8+, additive)

> **Current state (2026-12-03):** the block below is the original sketch; the implemented schema is V8 and V12-V15 (see §8.1, §8.2). Differences: the `narrative`, `document_narrative` and `source_credibility` tables do not exist (planned for M3.4); `claim_type` is FACT|ANNOUNCEMENT|ESTIMATE|FORECAST|OPINION; `extraction_run.status` also allows PARTIAL; `document.extraction_status` was retired in V14; `document_coin.method` LLM_CONFIRMED was retired in V14 (AI coin decisions live in `coin_confirmation`).

```
source            (existing; add) homepage_url, terms_url, terms_checked_at, content_policy
                                  HEADLINE_ONLY | EXCERPT | FEED_TEXT, self_interested bool
feed              (id, source_id → source, kind RSS|ATOM|GDELT_QUERY|YOUTUBE|GITHUB_RELEASES|DISCOURSE,
                   url UNIQUE, coin_id null → coin (official/project feeds), poll_minutes, enabled,
                   etag, last_modified, last_polled_at, last_success_at, consecutive_failures, last_error)
document          (id, source_id, first_feed_id, url, canonical_url, canonical_url_hash UNIQUE,
                   title, excerpt, text null, text_origin FEED|NONE, author null, language,
                   published_at, published_at_basis PROVIDER|RETRIEVED, retrieved_at, content_hash,
                   simhash bigint, duplicate_of null → document, event_id null → event,
                   extraction_status PENDING|DONE|FAILED|SKIPPED, extraction_attempts, next_attempt_at)
document_sighting (document_id, feed_id, guid, seen_at)           -- the same story seen in several feeds
event             (id, title, first_seen_at, last_seen_at, origin_document_id → document,
                   independent_origin_count, status UNCONFIRMED|CONFIRMED|CONFLICTING)
coin_alias        (coin_id, alias, kind NAME|TICKER|PROJECT|PRODUCT, match CASHTAG_ONLY|WORD|PHRASE,
                   ambiguous bool, added_by MANUAL|PROVIDER, note)
document_coin     (document_id, coin_id, method NAME|ALIAS|CASHTAG|TICKER|CONTRACT|OFFICIAL_FEED|LLM_CONFIRMED,
                   in_title bool, evidence_span, span_start, status LINKED|AMBIGUOUS|REJECTED)
extraction_run    (id, document_id, model, model_digest, prompt_version, schema_version,
                   started_at, finished_at, status OK|INVALID|FAILED, rejected_items, error)
claim             (id, document_id, extraction_run_id, coin_id null, text, claim_type
                   FACT|ESTIMATE|OPINION|SPECULATION|ANNOUNCEMENT, attributed_to null,
                   evidence_span, span_start, span_end, created_at)
document_sentiment(document_id, coin_id, extraction_run_id, label POSITIVE|NEGATIVE|NEUTRAL|MIXED,
                   evidence_span, span_start)
narrative         (key PK, label, description, active)                -- curated taxonomy, ~15 keys
document_narrative(document_id, narrative_key, extraction_run_id, evidence_span, span_start)
source_credibility(source_id, version, prior, basis, set_at)          -- append-only; source.credibility_prior = latest
```

**Relationships:**
- **Publishers and feeds:** a `source` publishes through one or more `feed`s, and a `feed` yields `document`s.
- **Duplicates:** a `document` belongs to at most one `event`, and may point to its earlier near-duplicate (`duplicate_of`).
- **Links to coins and AI output:** `document_coin` links documents to coins. Claims, sentiment and narratives always
  reference both the `document` and the `extraction_run` that produced them.
- **Re-extraction never edits:** a new prompt or model version writes new rows under a new run. Reads use the latest
  OK run per document.
- **Credibility is not stored as truth:** a claim's displayed credibility is computed at read time from the source
  prior and the event's corroboration.

**Storage policy:** keep feed-provided text only (`text_origin = FEED`). Article pages are never fetched and paywalls
are never bypassed. The UI shows excerpt plus link; full text is used only for analysis.

## 4. API endpoints

Everything sits under `/api/research`, needs a signed-in session, and uses CSRF on POSTs, like Phase 2.

| Method | Path | Returns |
|---|---|---|
| GET | `/sources` | Sources with type, credibility prior + basis, licence notes, content policy; their feeds with health (last success, failures) |
| POST | `/feeds` · PATCH `/feeds/{id}` | Add a feed (URL validated; the caller supplies `kind`) / enable, disable, change interval |
| GET | `/documents?coinId&sourceType&from&q` | Newest first: title, excerpt, link, source, published/retrieved times, coins (with method), event id, extraction status |
| GET | `/documents/{id}` | Document + sightings + coin links with spans + claims/sentiment/narratives with spans and run (model, digest, prompt version) |
| GET | `/events?coinId&from` · `/events/{id}` | Events with origin document, independent-origin count, status, member documents |
| GET | `/claims?coinId&type&from` | Claims with document link, span, source credibility, event corroboration |
| GET | `/coins/{coinId}/sentiment?days=30` | *Planned (M3.3c), not implemented.* Daily counts per label (not a score), each linking to its documents |
| GET | `/narratives?days=30` | *Planned (M3.4), not implemented.* Narrative counts by day, with documents |
| GET | `/status` | Document and feed counts, failing feeds, last poll runs. Extraction queue size and LLM reachability + model are on `GET /extraction/status` |
| POST | `/poll` · `/extract` | Run a poll or one extraction batch now (like `/api/universe/*`) |
| POST | `/documents/{id}/extract` · `/extraction/revalidate?limit&dryRun&maxRemovalShare` | Re-extract one document / re-check stored model answers under the current rules (dry run by default, no model call) |

## 5. Source evaluation

| Source | Access | Key | What we get | Terms status | Proposal |
|---|---|---|---|---|---|
| CoinDesk RSS | Public feed | No | Headline, summary/excerpt | General Terms of Use (2025-11-14) don't mention feeds; **unverified for automated reading** | Default, EXCERPT |
| Cointelegraph, Decrypt, Bitcoin Magazine RSS | Public feeds | No | Headline, summary, sometimes full text | Not checked yet | Default; verify terms in M3.1 |
| CryptoSlate RSS | Public feeds | No | Headline, summary | Feed page: "personal, informational and non-commercial reading"; no licence to republish (**verified via search excerpt**) | Default; matches personal use, display excerpt + link only |
| The Block | RSS where offered | No | Headline + link | Much content paywalled | HEADLINE_ONLY |
| Research desks / Substack `/feed` | Public feeds | No | Post text when published free | Per publication | Opt-in per feed |
| Official project blogs, GitHub `releases.atom`, governance Discourse `/latest.rss` | Public feeds | No | Announcements, releases, proposals | Generally public; self-interested | Default for members with known feeds; `self_interested = true` |
| Regulators (e.g. SEC press-release RSS) | Public feeds | No | Enforcement/approvals | US government works are public domain | Default |
| YouTube channel feed `feeds/videos.xml?channel_id=` | Public feed | No | Title, description, date (no transcripts) | Widely used; some channels reportedly return 404 | Optional, metadata only |
| GDELT DOC 2.0 API | Public API | No | Mainstream coverage search (URL, title, domain, time) | ~1 request / 5 s; **official terms page not found** | Optional discovery feed, HEADLINE_ONLY |
| CryptoPanic | API | **Yes (free)** | Aggregated crypto news, 5 req/s; free tier lacks metadata | Attribution wording unclear | Optional, disabled (like CMC) |
| Reddit | OAuth API | **Yes + approval** | Posts/comments | Responsible Builder Policy: approval required; reports of a 2027 sunset are unverified | Excluded by default; optional later |
| X | Paid API | Yes | — | Paid | Excluded (D6) |

Per source, every row stores `terms_url`, `terms_checked_at` and `content_policy`. A source whose terms are
unverified is labelled as such in `/sources`, exactly like the market providers in §2.1.

## 6. Deduplication and canonical source tracking

1. **Canonical URL** (as implemented after the M3.1 audit):
   - lowercase scheme and host, drop `www.`, in-page fragments and tracking parameters (`utm_*`, `fbclid`, …)
   - sort the remaining query parameters and strip a trailing slash
   - AMP paths, `ref`/`amp` parameters and route fragments (`#/…`) are kept, since they can name distinct pages; links to a bare site root are rejected
   - A SHA-256 of the result is unique: the same URL from two feeds becomes one document plus two `document_sighting`s.
2. **GUID:** not used for deduplication yet (recorded on sightings only).
3. **Near-duplicate:** a 64-bit SimHash of normalised title + first ~600 characters.
   - Hamming distance ≤ 3 within 72 h against documents from *other* publishers means syndication or a rewrite:
     `duplicate_of` = the earliest.
   - Rewrites that only cite a story (different text) are not duplicates; they go to step 4.
4. **Events:**
   - **Join rule:** a document joins an open event (last activity < 48 h) when they share at least one LINKED coin and
     title-token Jaccard with a member **from another publisher** is ≥ 0.4 (stop-words removed). Same-publisher titles
     never merge (release v1.0 vs v1.1). Link-based joins ("cites the origin URL") are not implemented: feeds carry no
     outbound links.
   - Documents with no LINKED coin form no event, so coinless coverage of the same story is not merged (M3.2 limit).
   - `origin_document_id` is the earliest by `published_at` (provider time only; retrieved-time documents can't
     claim origin).
   - `independent_origin_count` counts distinct publishers excluding duplicates, documents that cite the origin
     URL, and GDELT entries pointing at an already-held URL.
5. **Status:**
   - CONFIRMED: ≥ 2 independent origins, or one REGULATOR / OFFICIAL source about its own coin.
   - CONFLICTING: when extracted claims in the event disagree (set in M3.3).
   - Otherwise UNCONFIRMED.

No embeddings in Phase 3. The thresholds are constants tuned on a labelled fixture set (§9); embeddings stay a later
option if SimHash + Jaccard misses too much.

## 7. Coin matching

The universe is ~30 coins, so a curated dictionary beats NLP:

- **Strong matches**, linked directly:
  - the coin's full name as a whole phrase ("Bitcoin", "Ethereum", "Chainlink")
  - a cashtag (`$SOL`)
  - an exact contract address from `coin_contract`
  - an official feed tied to the coin
- **Ticker as a plain word:** only for tickers marked unambiguous ("BTC", "ETH", "XRP"). Ambiguous tickers are
  `AMBIGUOUS` unless a strong match for the same coin exists in the document:
  - English words and common terms: LINK, UNI, NEAR, SUI, TAO, ONE, ENA
  - "TON" versus Toncoin
  - project names reused by tokens
- **`coin_alias`** is curated once (~3–6 aliases per member) and seeded from provider names. Product names ("Base",
  "Solana Pay") are opt-in.
- **Relevance:** a title match outranks a body-only match (`in_title`). Lists of 10+ coins (market wraps) are linked
  but marked low-relevance and excluded from per-coin sentiment.
- **Ambiguity is never auto-resolved by rules.** The LLM may confirm or reject `AMBIGUOUS` candidates in M3.3. It may
  only choose from that candidate list, with a verbatim span.
- Non-members are not matched in Phase 3. A later universe change re-matches stored documents (cheap, deterministic).

## 8. AI integration boundaries

| AI does | AI never does |
|---|---|
| Split a document into claims, typed FACT/ESTIMATE/OPINION/SPECULATION/ANNOUNCEMENT, with who asserted them | Introduce a fact, number, date or name not present in the document |
| Per-coin sentiment label for coins already matched | Decide duplicates, events, coin matches (except confirming listed ambiguous candidates) or credibility |
| Pick narrative keys from the fixed taxonomy | Invent narrative keys, fetch URLs, call tools, or trigger any action |
| Confirm/reject ambiguous coin candidates | Write anything shown as fact without its source span beside it |

**Validation:** any failure rejects that item, and the reason is logged in `extraction_run.rejected_items`.
- JSON must match the schema.
- `evidence_span` must be a verbatim substring of the stored text (whitespace-normalised); offsets are recomputed by code.
- Every number in `claim.text` must appear in its span.
- `coin_id` must be in the document's candidate set, and narrative keys must be in the taxonomy.
- A run where more than half the items are rejected is marked `INVALID` and retried once; a second failure means `FAILED`.

**Prompt injection:**
- Document text goes inside a delimited untrusted-data block, and the model has no tools.
- Output is data only.
- Tests feed documents containing "ignore previous instructions…" and assert that nothing outside the schema is
  stored and no span outside the text is accepted.

**Model (decision R1):**

| Option | Cost | Privacy | Quality / ops |
|---|---|---|---|
| **Local Ollama** (recommended): an ~7–8B instruct model, 4-bit, fits 6 GB VRAM | ₱0 | Text never leaves the machine | Weaker than frontier models; laptop must be on; est. ~15–30 s per article, so ~300 articles/day ≈ 1–2.5 h of background work |
| Gemini API free tier | ₱0 | Free-tier prompts and outputs may be used to improve Google products and read by reviewers | Good quality; key required; rate limits vary by model |
| Claude Haiku (paid) | Low, but **not ₱0** | Not used for training | Best quality; needs the D5 spend cap |

- `LlmClient` stays provider-neutral, so switching is one class plus config.
- The model digest and prompt version are stored on every run, so results are reproducible and comparable when
  re-extracted.
- Temperature is 0.

### 8.1 M3.3 detailed design (approved 2026-11-29 with defaults)

**Decisions:**
- **E1:** benchmark qwen3.5:4b, qwen3:4b and phi4-mini, with qwen3.5:9b as a quality reference; the default is chosen from the report.
- **E2:** extraction is manual only (`POST /api/research/extract`). No scheduled extraction and no `ZENITH_EXTRACTION_ENABLED` switch exist; a scheduler switch is planned for M3.3c and needs owner approval after the benchmark passes.
- **E3:** only coin-linked, ambiguous-coin or regulator documents are extracted.
- **E4:** raw model output is stored, with the same retention as text.
- **E5:** Claude drafts labels for 40 real documents and you approve them; they are stored as references, not copies. (As built: the gold set is a git-ignored JSON file under `local-eval/gold/`, see docs/M3.3B_BENCHMARK.md; the `eval_label` table created in V13 is unused.)

**Workflow:** after the M3.2 analysis pass, extract eligible documents:
- visible in `research_document`, analysis current, `text_origin = FEED`, not a duplicate
- at least one LINKED or AMBIGUOUS coin, or a REGULATOR source

The call is `llm/OllamaLlmClient` → `localhost:11434/api/chat` with:
- `format` = the JSON schema, `stream: false`, `think: false`
- `options {temperature: 0, seed: 7, num_ctx: 8192}`

Text is split into 6,000-character chunks with 300 characters of overlap. Results are written only after re-checking the
quarantine in the same transaction.

**Model output (schema v1):**
- `claims` (≤ 15 per chunk): `text`, `type` FACT|ANNOUNCEMENT|ESTIMATE|FORECAST|OPINION, `category`
  DEVELOPMENT|CATALYST|RISK|REGULATORY|SECURITY_INCIDENT|MARKET_MOVE|ADOPTION|OTHER, `coins`, `attributed_to`,
  `time_reference`, `evidence`, `model_confidence`
- `sentiment` per coin, three separate dimensions:
  - `article_tone`: POSITIVE|NEGATIVE|NEUTRAL|MIXED
  - `market_sentiment_reported`: BULLISH|BEARISH|MIXED|NONE_REPORTED
  - `implication`: POSITIVE|NEGATIVE|NEUTRAL|UNCLEAR
  - each with its own `evidence`
- `ambiguous_coins`: CONFIRM|REJECT|UNSURE, with `evidence`

**Deterministic validation** (each rejection stored with its reason):
- schema, enums and length limits
- evidence verbatim in the title or text (whitespace and quote normalisation only); offsets are computed by code
- every number in a claim appears in its evidence
- ≥ 60% of the claim's content words appear in its evidence
- coins only from the document's candidates; a CONFIRM must quote the ticker
- a run with > 50% rejected or invalid JSON is retried once, then FAILED, with backoff

`evidence_strength` (STRONG/SUPPORTED/WEAK) is computed by code. The model's confidence is stored but labelled as a
self-report. Claims are always presented as "extracted, unverified". A validated CONFIRM sets `document_coin.method =
LLM_CONFIRMED`, recording which run decided it. CONFLICTING event detection is deferred to M3.4.

**V13:**
- `extraction_run`: model, digest, quantisation, Ollama version, prompt version + SHA-256, schema and validator
  versions, options, input SHA-256, chunks, token counts and timings, raw output, rejected items, status
  OK|PARTIAL|INVALID|FAILED
- `claim` and `claim_coin`
- `document_sentiment`
- `document` gains `extraction_status`, attempts, next attempt and `active_run_id`
- `document_coin` gains LLM_CONFIRMED and `confirmed_by_run_id` (both retired in V14, see §8.2)
- `eval_label`

Runs are never updated; re-processing writes new runs.

**API:**
- `GET /api/research/claims`
- `GET /api/research/documents/{id}` (plus claims, sentiment and runs)
- `GET /api/research/coins/{id}/sentiment` (daily counts, no blended score; planned for M3.3c, not implemented)
- `GET /api/research/runs/{id}`
- `GET /api/research/extraction/status`
- `POST /api/research/extract`, `POST /api/research/documents/{id}/extract`

**Evaluation:**
- **Datasets:** 30 synthetic documents (in the repository) plus 40 approved real-document labels (local).
- **Harness:** the Gradle `benchmark` task (test classpath, `ExtractionBenchmark`; `backend/build.gradle.kts`) writes reports to `local-eval/` (git-ignored); there is no `eval` Spring profile.
- **Metrics:** precision, recall, hallucination (automatic and manual), schema validity, per-dimension sentiment
  accuracy, ambiguous-coin decision accuracy, repeat-run identity, and speed and memory (median and 95th percentile
  seconds per document, tokens per second, peak GPU memory).

**Acceptance:**

| Area | Target |
|---|---|
| Stored claims with verbatim evidence | 100% |
| Unsupported information in 50 hand-reviewed accepted claims | 0 |
| Claim precision | ≥ 90% |
| Claim type accuracy | ≥ 85% |
| Claim recall | ≥ 70% |
| Schema valid on first attempt | ≥ 95% |
| Article-tone accuracy | ≥ 80% |
| Identical output across 3 repeat runs | ≥ 95% of documents |
| Speed with the chosen model | 95th percentile ≤ 60 s per document |
| Prompt-injection tests | 100% |

**Milestones:**
- **M3.3a:** foundation, using a fake model.
- **M3.3b:** Ollama client, benchmark and gold set. Pulling models (~3–9 GB) needs approval.
- **M3.3c:** ambiguous-coin confirmation, sentiment read models, UI and the scheduler switch.


### 8.2 M3.3a.1 extraction integrity (V14, after the M3.3a audit)

- **Sentiment (prompt/schema v2):** each dimension has its own evidence (`tone_evidence`, `market_evidence`,
  `implication_evidence`), validated separately and stored with its own field, offsets, text and strength, plus the
  chunk index. `market_evidence` is null exactly when the article reports no market sentiment. Validator-v1 rows keep
  their one shared passage as `legacySharedEvidence`; no dimension ever borrows another's evidence.
- **Run lifecycle:** every attempt is a run and is recorded as the document's latest attempt (`last_attempt_*`). The
  active run is separate: an OK run becomes active; a PARTIAL run only if there is no OK active run; INVALID and FAILED
  never. Promotion happens in the same transaction as the run; a trigger refuses an active run of another document or an
  unusable one. `document.extraction_status` (V13) is retired. Documents with a result are re-extracted only on request.
- **States** (document detail `extraction.state`, `/claims` `extractionState`):
  - COMPLETE: the active run is OK. Individual claims may have been rejected (`activeRunRejected`); that is claim-level
    rejection, not chunk failure.
  - PARTIAL: the active run is PARTIAL.
  - FAILED: there is no active result and the last attempt failed.
  - PENDING: eligible, not yet extracted.
  - NOT_ELIGIBLE.

  A COMPLETE extraction can still show `lastAttemptStatus = FAILED` after a failed re-extraction, with its earlier
  claims still visible.
- **Chunks: all-or-nothing.** A failed call or unusable JSON in any chunk fails the whole attempt; nothing from the
  other chunks is kept. `chunk_results` records each chunk as OK, CALL_FAILED, INVALID_JSON, SCHEMA_INVALID or
  NOT_ATTEMPTED. New runs are therefore OK, INVALID or FAILED; PARTIAL is reserved for a future policy that keeps the
  successful chunks.
- **Evidence and duplicates:** evidence is searched in the title, then only in the chunk the model saw, and its offsets
  are converted to the original document. Claims are duplicates only with the same type, normalised wording and
  passage, so distinct facts from one sentence stay separate, and a repeated sentence resolves to the occurrence the
  chunk contained.
- **AI coin decisions** are stored in `coin_confirmation` (run, decision, evidence offsets, chunk, reversal), never in
  `document_coin`, which stays exactly as the M3.2 matcher wrote it and may be rebuilt by re-analysis. The effective
  decision is the active run's, unless reverted. `LLM_CONFIRMED` is retired.
- **Instruction-like text** (an "ignore previous instructions" phrase, `you are now`, a `system:` line at the start of a
  line, the `<<<DOC-` marker) is flagged (`contains_instruction_text`) and capped at WEAK, not rejected: articles report
  on prompt injection legitimately. This reduces the risk; it does not solve prompt injection. Model output stays
  untrusted.
- **Prompt files** are pinned to LF in `.gitattributes`, so `prompt_sha256` and the text sent to the model are
  identical on every checkout.

## 9. Testing and acceptance

| Layer | Tests |
|---|---|
| Feed parsing | RSS 2.0, Atom, CDATA, missing dates, HTML in summaries, malformed XML (rejected, feed marked failed), recorded fixtures from each default feed |
| Polling | MockRestServiceServer: 304 Not Modified, ETag reuse, 429/Retry-After, one feed failing doesn't stop others, pause switch prevents requests |
| Canonical URL + dedup | Table of URL variants → same hash; syndicated pair → `duplicate_of`; rewrite with different text → not a duplicate |
| Events | Labelled fixture of ~50 real headlines: syndicated stories collapse to one event; unrelated same-coin stories don't merge; independent-origin counts match hand count |
| Coin matching | Ambiguous-ticker suite ("link to the article", "near term", "uni students") → no link; cashtags and names → link; contract address → link |
| Extraction | Fake `LlmClient` returning fabricated spans, extra coins, unknown narratives, invented numbers → all rejected; valid output stored with offsets; injection documents |
| Live model smoke test | Opt-in (tagged), against the local Ollama model on 10 fixture articles: report rejection rate |
| Migrations | Additive; existing market data untouched (extends MigrationPreservationTest) |

**Phase acceptance (extends the roadmap row):**
- **Ingestion:** 7 days of live polling with no lost items (every feed item has a document or sighting) and feed
  failures visible in `/status`.
- **Dedup quality:** on 3 hand-checked days, ≥ 95% of syndicated duplicates collapse, and no unrelated stories merge.
- **Coin matching quality:** on 100 hand-labelled document–coin pairs, precision ≥ 95% (recall secondary).
- **Extraction safety:** 100% of stored claims have verbatim spans (enforced by a database-level check job). On 50
  hand-reviewed claims, ≤ 5% are misclassified by type and 0 contain information absent from the span.
- **Intelligence UI:** every item shows source, published and retrieved times, link and credibility basis.

## 10. Milestones

| Milestone | Scope | Depends on | Done when |
|---|---|---|---|
| **M3.1 Feeds and documents** | V8 (`feed`, `document`, `document_sighting`, source columns); StAX feed parser; polling with conditional GET; canonical URL; jsoup text; default feed seed; `/sources`, `/documents`, `/status`, `/poll`; minimal Intelligence list in UI | Phase 2 | Live poll of default feeds; no item loss; pause respected |
| **M3.2 Dedup, events, coin matching** | SimHash, events, independent origins; `coin_alias` seed for members; matcher; `/events`; coin page "News" tab | M3.1 | Dedup and matching acceptance above |
| **M3.3 AI extraction** | Split into M3.3a/b/c, see §8.1 | M3.2; R1 decided | §8.1 acceptance |
| **M3.4 Credibility, narratives, UI** | `source_credibility` (versioned priors with written basis); narrative taxonomy + tagging; sentiment and narrative read models; Intelligence feed UI with evidence spans and filters | M3.3 | UI acceptance; every claim traceable in two clicks |

**Parallelism:** M3.1 must come first. The coin-alias curation (data, not code) can be prepared while M3.1 is built.
M3.3's validator and fake-LLM tests don't need a model downloaded.

## 11. Risks, trade-offs and open decisions

**Decisions (resolved 2026-11-29, see Status):**
- **R1 — LLM provider:**
  - Local Ollama (recommended, ₱0, private).
  - Gemini free tier (₱0, but data used by Google).
  - Claude Haiku (paid; requires setting D5's cap).
- **R2 — New dependency:** jsoup for HTML to text and link extraction (recommended; hand-rolling HTML sanitising is
  error-prone). The alternative is JDK only, at the risk of tags or entities leaking into spans.
- **R3 — Default feed list:** proposed CoinDesk, Cointelegraph, Decrypt, Bitcoin Magazine, CryptoSlate, The Block
  (headline only), SEC press releases, plus official/GitHub feeds for members where they exist. Add or remove before
  M3.1.
- **R4 — Optional sources:**
  - GDELT, YouTube channel feeds and CryptoPanic (free key) are disabled by default; turn any on?
  - Reddit only if you want to apply for API approval.
- **R5 — Text retention:** keep feed-provided text indefinitely, or for N days and keep only excerpts and spans after
  that.

**Risks:**
- **Licensing:** most publishers' RSS terms are unverified, as with the market providers. Mitigations:
  - feed-provided text only and excerpt + link display
  - personal use, terms recorded per source
  - any source can be disabled
- **Local model quality and speed:** an 8B model will misclassify some claims, and the span validator can only catch
  invention, not mislabelling. Mitigations:
  - hand-review metrics in acceptance
  - the provider can be switched later without schema change
  - extraction runs only while the laptop is on
- **Feed volatility:** feeds move, truncate or die. Mitigations: health in `/status` and failure backoff.
- **Coverage bias:** RSS covers large publishers; small-cap coins get little news. Absence of news must read as
  "no coverage", never as neutral sentiment.
- **Ticker ambiguity:** this design favours precision over recall; some genuine mentions will stay `AMBIGUOUS`.
- **Event clustering errors:** fixed thresholds fail on unusual headlines. Mitigation: events are advisory in
  Phase 3; nothing scores off them until Phase 5.

**Trade-offs chosen:**
- SimHash + Jaccard over embeddings: no model or dependency, explainable, a bit less recall.
- Curated aliases over NER: precise for a 30-coin universe, but manual upkeep when membership changes.
- Labelled sentiment counts over a numeric score: no false precision. Phase 4's sentiment module can derive a score
  with its own method.
- Read-time credibility over stored scores: no stale "truth" values, slightly more work per read.

## Sources (checked 2026-11-29)

- Reddit API access and approval: [Free Reddit API in 2026](https://apiserpent.com/blog/free-reddit-api), [Reddit API Pricing 2026](https://data365.co/blog/reddit-api-pricing), [Responsible Builder Policy summary](https://www.redditapis.com/reddit-responsible-builder-policy) (third-party; Reddit's own pages not retrieved)
- CryptoPanic API: [cryptopanic.com/developers/api/about](https://cryptopanic.com/developers/api/about)
- GDELT DOC 2.0: [GDELT DOC 2.0 API debuts](https://blog.gdeltproject.org/gdelt-doc-2-0-api-debuts/), [rate limiting note](https://blog.gdeltproject.org/?p=15416), [Jentic API summary](https://jentic.com/apis/api.gdeltproject.org/gdelt.md)
- CoinDesk terms: [coindesk.com/terms](https://coindesk.com/terms/); CryptoSlate feeds policy: [cryptoslate.com/feeds](https://cryptoslate.com/feeds/)
- Gemini API data use: [Gemini API billing](https://ai.google.dev/gemini-api/docs/billing?authuser=9), [terms archive](https://ai.google.dev/gemini-api/terms-archive/terms_10_07_25?authuser=3)
- YouTube channel feeds: [LexisNexis tip (2026-07-30)](https://www.lexisnexis.com/community/infopro/b/researchtip/posts/adding-a-youtube-channel-rss-feed-to-newsdesk), [404 reports](https://discuss.ai.google.dev/t/youtube-rss-feed-endpoint-returns-404-errors/113379)

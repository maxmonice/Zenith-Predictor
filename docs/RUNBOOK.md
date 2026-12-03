# Runbook (local use)

Zenith is a personal tool meant to run on `localhost` only. Commands below are from the repo files (`docker-compose.yml`, `.env.example`, `backend/src/main/resources/application.yml`, `backend/build.gradle.kts`, `frontend/package.json`).

## Run locally
Requirements: JDK (build toolchain asks for 25 and compiles to Java 21), Node 22.12+ (Vite 8 builds on 20.19+, but `npm test` needs Node 22.6+), Docker.

1. `Copy-Item .env.example .env` (PowerShell) or `cp .env.example .env`. Never commit `.env`. Fill in `DB_PASSWORD` (compose refuses to start without it), `ZENITH_ADMIN_USERNAME` and `ZENITH_ADMIN_PASSWORD` (12+ characters; the admin is created on first start only if no user exists). The backend reads the repo-root `.env` (`spring.config.import`); real environment variables win.
2. `docker compose up -d` : PostgreSQL 16 on `127.0.0.1:${DB_PORT:-5432}`, volume `zenith-pg`.
3. `cd backend; .\gradlew.bat bootRun` (`./gradlew bootRun` elsewhere) : http://localhost:8080, applies Flyway migrations.
4. `cd frontend; npm install; npm run dev` : http://localhost:5173, proxies `/api` to :8080.

### Switches (env vars or `.env`)
| Variable | Default | Effect |
|---|---|---|
| `ZENITH_JOBS_ENABLED` | `true` | `false` removes the scheduled jobs entirely (used by tests). |
| `ZENITH_INGESTION_PAUSED` | `true` | Scheduler makes no provider calls and does not poll feeds; stored data and API reads still work. `false` lets it ingest (spends CoinPaprika quota, ~40 calls/hour). Manual `POST /api/universe/*` calls still run. |
| `ZENITH_ANALYSIS_PAUSED` | `false` | Independent of the ingestion flag. `false`: the scheduler analyses stored research documents (database only, no network, no LLM) even while ingestion is paused, writing coin links, events and snapshots. `true` stops that. Back up first (below). |
| `ZENITH_ANALYSIS_MAX_DOCUMENTS_PER_TICK` | `200` | Most documents the scheduler analyses per tick (every 5 min); remaining ones continue next tick (INFO log: processed N, pending M remaining). Must be >= 1, else WARN and 200. Manual analyze/reanalyze are uncapped. |
| `ZENITH_RESEARCH_ALLOWED_FEED_HOSTS` | empty | Exact `host:port` list (comma separated) allowed to be private/loopback, checked on every redirect hop. `ZENITH_RESEARCH_ALLOW_PRIVATE_FEEDS=true` is the deprecated global form (logs a warning).
| `ZENITH_RESEARCH_EXTERNAL_POLLING` | `false` | Arms fetching of feeds on public addresses (scheduler and `POST /api/research/poll`). Off: such feeds fail with `external-polling-disabled`, nothing leaves the machine. Loopback/private destinations are unaffected. |
| `ZENITH_RESEARCH_ALLOW_UNVERIFIED` | `false` | Poll news feeds whose terms are unverified (see `GET /api/research/sources`). |
| `ZENITH_RESEARCH_CONTACT` | empty | `"Name email"` User-Agent, sent only to the SEC feed; empty means SEC is skipped. |
| `ZENITH_ADMIN_USERNAME` / `ZENITH_ADMIN_PASSWORD` | empty | First-start admin account. |

Market-provider variables (`ZENITH_MARKET_PROVIDER`, `ZENITH_CANDLE_PROVIDERS`, `ZENITH_CROSSCHECK_PROVIDER`, `ZENITH_CANDLE_BACKFILL_DAYS`) are documented in `.env.example`, together with `ZENITH_COOKIE_SECURE`, `ZENITH_RESEARCH_ALLOW_PRIVATE_FEEDS`, `ZENITH_JOBS_ENABLED` and `ZENITH_COINPAPRIKA_REQUESTS_PER_HOUR`; defaults are keyless.

## Tests
- Backend: `cd backend; .\gradlew.bat test` (Testcontainers starts its own Postgres, so Docker must be running).
- Frontend: `cd frontend; npm run build; npm run lint; npm test`.
- CI: `.github/workflows/ci.yml` runs both on push/PR.

## Backup and restore (high level)
Data lives in the Docker volume `zenith-pg`. Back up with `pg_dump` through the container, for example `docker compose exec postgres pg_dump -U zenith zenith > zenith.sql` (use your `DB_USER`/`DB_NAME`), and keep the dump outside the repo (it contains collected data). Restore into an empty database with `psql` the same way, then start the backend. Do not run `docker compose down -v`: it deletes the volume. Take a dump before the first start of a newer branch (and before the first start with jobs enabled, because analysis now runs while ingestion is paused) against a database you care about: Flyway applies new migrations at startup (for example V15 from branch `m3.3b-gate2`). Test a restore on a scratch database before relying on a backup. (The dump commands are standard Postgres usage, not scripts in this repo.)

## Security posture (localhost only)
- Login throttling is on (`zenith.security.login-throttle.*`: 10 failed attempts per address+username within 10 minutes lock that key for 5 minutes with HTTP 429 and `Retry-After`; success clears it). It is in-memory (resets on restart, single instance) and keys on the remote address, which is the proxy's address behind a reverse proxy. `enabled: false` turns it off.
- The session cookie is `HttpOnly` and `SameSite=Strict`; `Secure` is controlled by `ZENITH_COOKIE_SECURE` (default `false`, so plain `http://localhost` works). Set it to `true` behind HTTPS; behind a TLS-terminating proxy also configure forwarded headers (`server.forward-headers-strategy`) so the CSRF cookie is marked correctly (not verified here). Session timeout is an explicit 30 minutes.
- Feed URLs are checked when a feed is added and again at every fetch and redirect hop (fail closed): loopback, private, link-local, multicast, carrier-grade NAT (100.64.0.0/10), reserved and documentation ranges and embedded-IPv4 forms are refused, as are credentials, non-http(s) schemes, https-to-http redirects and more than 3 redirects. Every address a host resolves to must pass; the validated address is pinned for the connection with TLS verified against the original host name. Pinning needs the JDK resolver hook to load. It loads under `bootRun`, a plain classpath and the Spring Boot jar (verified), but it does not load if the JVM's first name lookup runs on a thread whose context class loader is the system loader. Then the fetch is refused with the reason `pinning-unavailable` before any connection (fail closed; there is deliberately no option to run unpinned) and the cure is a deployment change (run exploded, or put the hook on the system class path). The first fetch logs one INFO line when pinning is confirmed active. The pin is set right after validation and the JDK address cache is read back and must hold only validated addresses. **External polling gate:** `ZENITH_RESEARCH_EXTERNAL_POLLING` (default `false`) must be `true` before a feed whose addresses are all public is fetched; otherwise the fetch fails with `external-polling-disabled` (no connection; the feed backs off like any failing feed). Startup logs one INFO line saying whether it is armed. Loopback and private destinations (the ES-1 gate on 127.0.0.1, test servers, hosts allowed by `ZENITH_RESEARCH_ALLOWED_FEED_HOSTS`) are not external and are not affected. Log lines, stored errors and API messages show URLs without userinfo, query or fragment. Bodies are cut at 5 MB while streaming; feed health shows a fixed reason (`blocked-address`, `too-many-redirects`, `http-403`, ...), never a host or address.
- The LLM client is off by default (`zenith.llm.provider=none`); `ollama` needs an explicitly chosen `zenith.llm.ollama.model`.
- Postgres is bound to `127.0.0.1`. Do not expose the backend or database to a network without HTTPS, `Secure` cookies and a review of the points above.

## Troubleshooting
- **409 "Another market job is already running"**: a universe/enrichment job holds the in-process lock (`UniverseService.JobBusyException`). Wait for it to finish and retry. A restart clears the lock. Scheduled passes that find another run active just log "skipped: already running".
- **Flyway checksum / validation error at startup**: an applied migration file differs from what the database recorded (e.g. an edited V15; see `docs/M3.3B_REEXTRACTION.md`). Do not edit applied migrations. For a disposable dev database, recreate it; otherwise undo the schema change by hand and run `flyway repair`. Back up first.
- **`DB_PASSWORD` error from compose**: `.env` is missing or `DB_PASSWORD` is empty.
- **New frontend file is ignored by `npm run build`**: `frontend/tsconfig.app.json` lists sources in `files` (not `include`). Add the new `src` file there.
- **Backend cannot find a JDK 25 toolchain**: install JDK 25, or change the `shortcut:` line in `backend/build.gradle.kts` to JDK 21.

## Upgrade notes (branch m3.3b-gate2 and later)
- **Public feeds are off until armed.** Set `ZENITH_RESEARCH_EXTERNAL_POLLING=true` and restart to let the scheduler or `POST /api/research/poll` fetch feeds on public addresses. A fresh database seeds about 11 real-URL feeds, 7 of them enabled; without the variable they fail with `external-polling-disabled` and make no connection. The ES-1 loopback gate and other private destinations are not affected. Review `GET /api/research/sources` (terms status) before arming.
- **Analysis runs while ingestion is paused** (`ZENITH_ANALYSIS_PAUSED=false` default, at most `ZENITH_ANALYSIS_MAX_DOCUMENTS_PER_TICK` per tick). It writes derived rows to the database and `job_run` rows (`research-analysis`). Take a dump before the first start with jobs enabled; the ES-1 main-DB fingerprint will legitimately change after such a start and has to be re-baselined.
- **Reading `job_run` for the analysis job:** `SUCCEEDED` with an empty `error` is a clean tick. `SUCCEEDED` with `error` starting `PARTIAL:` means some documents failed (count in `items_rejected`, they stay pending and are retried). `FAILED` with a `FAILED:` note means every attempted document failed. Always check `error`, not only `status`.
- **Pinning must be active** or hostname feeds fail with `pinning-unavailable` (see Security posture).

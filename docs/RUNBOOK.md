# Runbook (local use)

Zenith is a personal tool meant to run on `localhost` only. Commands below are from the repo files (`docker-compose.yml`, `.env.example`, `backend/src/main/resources/application.yml`, `backend/build.gradle.kts`, `frontend/package.json`).

## Run locally
Requirements: JDK (build toolchain asks for 25 and compiles to Java 21), Node 20.19+ / 22.12+ (Vite 8), Docker.

1. `Copy-Item .env.example .env` (PowerShell) or `cp .env.example .env`. Never commit `.env`. Fill in `DB_PASSWORD` (compose refuses to start without it), `ZENITH_ADMIN_USERNAME` and `ZENITH_ADMIN_PASSWORD` (12+ characters; the admin is created on first start only if no user exists). The backend reads the repo-root `.env` (`spring.config.import`); real environment variables win.
2. `docker compose up -d` : PostgreSQL 16 on `127.0.0.1:${DB_PORT:-5432}`, volume `zenith-pg`.
3. `cd backend; .\gradlew.bat bootRun` (`./gradlew bootRun` elsewhere) : http://localhost:8080, applies Flyway migrations.
4. `cd frontend; npm install; npm run dev` : http://localhost:5173, proxies `/api` to :8080.

### Switches (env vars or `.env`)
| Variable | Default | Effect |
|---|---|---|
| `ZENITH_JOBS_ENABLED` | `true` | `false` removes the scheduled jobs entirely (used by tests). |
| `ZENITH_INGESTION_PAUSED` | `true` | Scheduler makes no provider calls; stored data and API reads still work. `false` lets it ingest (spends CoinPaprika quota, ~40 calls/hour). Manual `POST /api/universe/*` calls still run. |
| `ZENITH_RESEARCH_ALLOW_UNVERIFIED` | `false` | Poll news feeds whose terms are unverified (see `GET /api/research/sources`). |
| `ZENITH_RESEARCH_CONTACT` | empty | `"Name email"` User-Agent, sent only to the SEC feed; empty means SEC is skipped. |
| `ZENITH_ADMIN_USERNAME` / `ZENITH_ADMIN_PASSWORD` | empty | First-start admin account. |

Market-provider variables (`ZENITH_MARKET_PROVIDER`, `ZENITH_CANDLE_PROVIDERS`, `ZENITH_CROSSCHECK_PROVIDER`, `ZENITH_CANDLE_BACKFILL_DAYS`) are documented in `.env.example`; defaults are keyless.

## Tests
- Backend: `cd backend; .\gradlew.bat test` (Testcontainers starts its own Postgres, so Docker must be running).
- Frontend: `cd frontend; npm run build; npm run lint; npm test`.
- CI: `.github/workflows/ci.yml` runs both on push/PR (once the repo is pushed).

## Backup and restore (high level)
Data lives in the Docker volume `zenith-pg`. Back up with `pg_dump` through the container, for example `docker compose exec postgres pg_dump -U zenith zenith > zenith.sql` (use your `DB_USER`/`DB_NAME`), and keep the dump outside the repo (it contains collected data). Restore into an empty database with `psql` the same way, then start the backend. Do not run `docker compose down -v`: it deletes the volume. Test a restore on a scratch database before relying on a backup. (The dump commands are standard Postgres usage, not scripts in this repo.)

## Security posture (localhost only)
- Login throttling is on (`zenith.security.login-throttle.*`: 10 failed attempts per address+username within 10 minutes lock that key for 5 minutes with HTTP 429 and `Retry-After`; success clears it). It is in-memory (resets on restart, single instance) and keys on the remote address, which is the proxy's address behind a reverse proxy. `enabled: false` turns it off.
- The session cookie is `HttpOnly` and `SameSite=Strict`; `Secure` is controlled by `ZENITH_COOKIE_SECURE` (default `false`, so plain `http://localhost` works). Set it to `true` behind HTTPS; behind a TLS-terminating proxy also configure forwarded headers (`server.forward-headers-strategy`) so the CSRF cookie is marked correctly (not verified here). Session timeout is an explicit 30 minutes.
- `POST /api/research/feeds` rejects feed URLs whose host is a literal or resolved loopback/private/link-local/multicast address, URLs with credentials and non-http(s) schemes (`ZENITH_RESEARCH_ALLOW_PRIVATE_FEEDS=true` disables this, needed only for isolated test setups). It does not defend against DNS rebinding or redirects.
- The LLM client is off by default (`zenith.llm.provider=none`); `ollama` needs an explicitly chosen `zenith.llm.ollama.model`.
- Postgres is bound to `127.0.0.1`. Do not expose the backend or database to a network without HTTPS, `Secure` cookies and a review of the points above.

## Troubleshooting
- **409 "Another market job is already running"**: a universe/enrichment job holds the in-process lock (`UniverseService.JobBusyException`). Wait for it to finish and retry. A restart clears the lock. Scheduled passes that find another run active just log "skipped: already running".
- **Flyway checksum / validation error at startup**: an applied migration file differs from what the database recorded (e.g. an edited V15; see `docs/M3.3B_REEXTRACTION.md`). Do not edit applied migrations. For a disposable dev database, recreate it; otherwise undo the schema change by hand and run `flyway repair`. Back up first.
- **`DB_PASSWORD` error from compose**: `.env` is missing or `DB_PASSWORD` is empty.
- **New frontend file is ignored by `npm run build`**: `frontend/tsconfig.app.json` lists sources in `files` (not `include`). Add the new `src` file there.
- **Backend cannot find a JDK 25 toolchain**: install JDK 25, or change the `shortcut:` line in `backend/build.gradle.kts` to JDK 21.

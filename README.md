# Zenith Predictor

Crypto research and investment-intelligence platform. Architecture and roadmap: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

## Requirements

- JDK 21+ (`JAVA_HOME`; JDK 25 works — the build targets Java 21)
- Node 20+
- Docker Desktop (PostgreSQL and integration tests)

## Run locally

```powershell
Copy-Item .env.example .env   # then fill in DB_PASSWORD and the ZENITH_ADMIN_* values
docker compose up -d          # PostgreSQL 16 on 127.0.0.1:5432
cd backend; .\gradlew.bat bootRun     # http://localhost:8080, applies Flyway migrations, creates the admin user
cd frontend; npm install; npm run dev # http://localhost:5173 (proxies /api to :8080)
```

## Tests

```powershell
cd backend; .\gradlew.bat test   # database tests run only when Docker is available (Testcontainers)
cd frontend; npm run build; npm run lint
```

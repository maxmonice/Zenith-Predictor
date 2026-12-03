# Zenith Crypto Intelligence: instructions for Claude sessions

Read `docs/OPERATING_MODEL.md` first. It defines the Head/Worker chain of command, owner-approval boundaries, protected assets and the ES-1 acquisition limits.

Standing rules (from the owner, 2026-12-03):
- Do not commit or push unless separately authorized. Never expose secrets (`local-eval/es1/ops/es1.env`, `.env`).
- Never modify gold-v1, gold-v2, historical runs or replays; version successors instead.
- The ES-1 pilot is CryptoSlate-only until the 2026-12-18 checkpoint; no extra sources, article fetching or scheduler-test requests. Check `local-eval/es1/STAGE2-STATUS.md` and run `python local-eval/es1/ops/stage2/monitor.py` (read-only) at session start.
- Persistent project records live in `local-eval/project/` (roadmap, decision log, assignments, risks, completion checklist).
- Java 21 (JDK 25 toolchain), Spring Boot 3.5, Gradle, Postgres 16 in Docker; main DB on port 5432 is not for experiments.

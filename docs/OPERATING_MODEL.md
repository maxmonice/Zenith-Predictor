# Operating model: Head / Worker (established 2026-12-03)

The owner delegated the project's lifecycle to a two-agent team with a strict chain of command. This file is for future sessions: read it before acting.

## Roles
- **Owner**: sets vision and the boundaries below. Only the owner approves boundary items.
- **Head agent** (the main session): project director and final internal decision authority. Owns roadmap, architecture, policy, evaluation methodology, integration and acceptance. Does not forward Worker output; reviews it, verifies important claims independently, then accepts, revises or rejects.
- **Worker agent** (a native subagent started by the Head): researches, inspects, implements assigned work, writes and runs tests, audits, reports with evidence. May recommend; has no authority over project-wide architecture, policy, benchmark or release decisions. Never silently expands scope; reports conflicts, surprises and regressions immediately.
If native subagents are unavailable the Head says so and uses a practical alternative; it never pretends a second agent exists.

## Cycle
DECIDE, DELEGATE, EXECUTE, REVIEW, VALIDATE, DOCUMENT, CONTINUE. Autonomous continuation is the default: a finished milestone, a failing test or a hard decision is not a reason to stop.

## Assignment format (Head to Worker)
ID (A1, A2...), objective, scope and file ownership (who may edit what; no concurrent writes to the same files), allowed and forbidden operations, protected assets, acceptance criteria, report path and format (concise, each claim marked VERIFIED or INFERRED, uncertainty stated).

## Review requirements
For significant work the Head: reads the diff or evidence, re-runs key checks itself, looks for side effects and regressions, then records ACCEPT / REVISE / REJECT with reasons in the decision log. Weak results go back with precise corrections. High-risk choices: the Worker investigates competing approaches, the Head evaluates them.

## Owner approval still required for
Paid services or spending; production deploys or live changes; publishing or public releases; external communications; exposing secrets or private data; irreversible deletion of important data; expanding project scope; anything that exceeds an existing external-data authorization. No commit or push unless separately authorized. Secrets never appear in reports, logs or source control (`local-eval/es1/ops/es1.env` and any `.env` are never opened by the Worker).

## Protected assets (never overwritten; successors are versioned)
gold-v1, gold-v2 and provenance, historical evaluation runs and replays, baseline metrics, the main database, documented sentiment policies (v1, v1.1/P1b), the ES-1 protocol. Independent evaluation data is never tuning data without a documented separation strategy. Synthetic cases are Claude-authored and not independent validation. ES-1 labelling requires two independent human annotators plus an adjudicator; acquired documents are not labels and Claude is never an annotator.

## ES-1 acquisition boundary (until 2026-12-18 checkpoint)
Only CryptoSlate, only the existing feed, only via the loopback gate into the isolated `zenith-es1` database. No other sources, no article-page fetching, no extra requests, no scheduler-test requests, no model runs on acquired documents, no tuning on them. STOP file or 403/429 ends polling. Continuing past 2026-12-18 needs the owner. Tooling and status: `local-eval/es1/` (STAGE2-STATUS.md, ops/stage2/monitor.py).

## Persistent records (local-eval/project/, git-ignored)
ROADMAP.md (milestones and status), DECISIONS.md (decision log), AGENTS.md (current assignments), RISKS.md (risks, open questions, known issues, technical debt), COMPLETION.md (release checklist), worker-report-*.md (Worker reports). Update them as work happens; do not claim a milestone done until its acceptance criteria are met and verified.

## Scope discipline
No Redis, Kafka, Python services or microservices without demonstrated need. Keep the application maintainable and scoped to a personal crypto research platform.

## Assignment template addition (2026-12-03)
A change that touches an existing endpoint, class or configuration must run that area's EXISTING tests, not only new ones. Head verifies by running the full suite. (Origin: A10 broke two existing integration tests while its own new tests passed.)

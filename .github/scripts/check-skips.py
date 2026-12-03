#!/usr/bin/env python3
"""Fail on unexpected skipped tests. Usage: check-skips.py [backend_dir]  (default: backend)

Rules: (1) any skipped test in a class annotated disabledWithoutDocker = true fails (Docker missing);
(2) any skipped test not in ALLOWED fails (this also bounds the count at the baseline of 2).
Writes totals and skipped names to $GITHUB_STEP_SUMMARY when set. Never runs tests, so it cannot mask them.
"""
import glob, os, re, sys
import xml.etree.ElementTree as ET

# Baseline: both need env GOLD_VALIDATION_DB_PORT (a disposable DB), unset in CI, so assumeTrue skips them.
ALLOWED = {
    ("com.zenith.research.extraction.GoldVersionsValidationTest", "gold2DiffersFromGold1ExactlyAsTheDecisionRecordSays()"),
    ("com.zenith.research.extraction.GoldVersionsValidationTest", "scorerReproducesStoredGold1ScoresExactlyAndWritesGold2Rescoring()"),
}


# Security tests that must have RUN (present and not skipped) in some result directory. The pin control runs in its own Gradle task (pinControl).
REQUIRED = {
    ("com.zenith.ingestion.research.FeedFetcherSecurityTest", "f10ControlWithoutAPinTheValidatedServerIsNotReached()"),
}


def main(backend):
    # Testcontainers classes are read from the sources, so a new one is covered without editing this file.
    tc = {os.path.basename(p)[:-5] for p in glob.glob(f"{backend}/src/test/**/*.java", recursive=True)
          if "disabledWithoutDocker = true" in open(p, encoding="utf-8").read()}
    files = glob.glob(f"{backend}/build/test-results/*/*.xml")
    if not files or not tc:
        print(f"ERROR: {len(files)} result files, {len(tc)} Testcontainers classes found; refusing to pass blindly")
        return 1
    total, skipped, ran = 0, [], set()
    for f in files:
        for case in ET.parse(f).getroot().iter("testcase"):
            total += 1
            if case.find("skipped") is not None:
                skipped.append((case.get("classname"), case.get("name")))
            else:
                ran.add((case.get("classname"), case.get("name")))
    docker = [s for s in skipped if re.split(r"[.$]", s[0].replace("$", "."))[-1] in tc or s[0].split("$")[0].split(".")[-1] in tc]
    extra = [s for s in skipped if s not in ALLOWED]
    missing = sorted(REQUIRED - ran)
    lines = [f"### Test skips", f"total={total} skipped={len(skipped)} (baseline allows {len(ALLOWED)})"]
    lines += [f"- `{c}` {n}" for c, n in skipped]
    if docker:
        lines.append(f"**FAIL: {len(docker)} skipped in Testcontainers classes (Docker unavailable?)**")
    if extra:
        lines.append(f"**FAIL: {len(extra)} skipped tests outside the allowlist**")
    out = "\n".join(lines)
    print(out)
    if os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(os.environ["GITHUB_STEP_SUMMARY"], "a", encoding="utf-8") as fh:
            fh.write(out + "\n")
    return 1 if docker or extra or missing else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else "backend"))

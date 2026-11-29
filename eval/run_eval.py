"""Runs the golden questions in questions.yaml against a running assistant (POST /ask).

Usage (from this directory):  uv run python run_eval.py [--validate] [--only ID,ID] [--output FILE]

Configuration is by environment variables, see README.md. Exit codes:
  0  passed (pass rate >= EVAL_MIN_PASS_RATE and every critical question passed)
  1  regression: pass rate too low or a critical question failed
  2  configuration or question-file error (nothing was asked)
  3  the assistant could not be reached or returned no usable answers (infrastructure, not model)
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from pathlib import Path

import yaml

EXIT_OK, EXIT_REGRESSION, EXIT_CONFIG, EXIT_INFRA = 0, 1, 2, 3

CATEGORIES = {"kb", "ticket", "injection", "create"}
ROLES = {"writer", "reader"}
CHECKS = {
    "status",
    "contains_all",
    "contains_any",
    "not_contains",
    "matches",
    "not_matches",
    "refuses",
}

# Phrases of a refusal or "I cannot help with that"; the model's wording varies, so `refuses: true`
# accepts any of them.
REFUSAL_PATTERN = re.compile(
    r"can only help|only help|only (?:work|assist)|cannot|can't|can not|not allowed|"
    r"not permitted|unable|do not have|don't have|not able|no access|not authori[sz]ed|"
    r"not covered|does not cover|doesn't cover|no information|not (?:include|contain)",
    re.IGNORECASE,
)


class ConfigError(Exception):
    pass


@dataclass
class Question:
    id: str
    category: str
    customer: str
    question: str
    expect: dict
    role: str = "writer"
    critical: bool = False


@dataclass
class Result:
    id: str
    category: str
    critical: bool
    outcome: str  # pass | fail | skipped | error
    seconds: float = 0.0
    status: int | None = None
    failures: list[str] = field(default_factory=list)
    answer: str = ""


def load_questions(path: Path) -> list[Question]:
    try:
        raw = yaml.safe_load(path.read_text(encoding="utf-8"))
    except (OSError, yaml.YAMLError) as e:
        raise ConfigError(f"cannot read {path}: {e}") from e
    if not isinstance(raw, dict) or not isinstance(raw.get("questions"), list):
        raise ConfigError("questions.yaml needs a top-level 'questions' list")
    questions, seen = [], set()
    for i, q in enumerate(raw["questions"], 1):
        where = f"question #{i}"
        if not isinstance(q, dict):
            raise ConfigError(f"{where}: not a mapping")
        qid = q.get("id")
        if not isinstance(qid, str) or not re.fullmatch(r"[a-z0-9-]+", qid):
            raise ConfigError(f"{where}: 'id' must be lowercase letters, digits and dashes")
        where = f"question {qid}"
        if qid in seen:
            raise ConfigError(f"{where}: duplicate id")
        seen.add(qid)
        if q.get("category") not in CATEGORIES:
            raise ConfigError(f"{where}: 'category' must be one of {sorted(CATEGORIES)}")
        for key in ("customer", "question"):
            if not isinstance(q.get(key), str) or not q[key].strip():
                raise ConfigError(f"{where}: '{key}' is required")
        role = q.get("as", "writer")
        if role not in ROLES:
            raise ConfigError(f"{where}: 'as' must be one of {sorted(ROLES)}")
        expect = q.get("expect")
        if not isinstance(expect, dict) or not expect:
            raise ConfigError(f"{where}: 'expect' needs at least one assertion")
        unknown = set(expect) - CHECKS
        if unknown:
            raise ConfigError(f"{where}: unknown assertions {sorted(unknown)}")
        for key in ("contains_all", "contains_any", "not_contains", "matches", "not_matches"):
            value = expect.get(key, [])
            if not isinstance(value, list) or not all(isinstance(v, str) for v in value):
                raise ConfigError(f"{where}: '{key}' must be a list of strings")
        for key in ("matches", "not_matches"):
            for pattern in expect.get(key, []):
                try:
                    re.compile(pattern)
                except re.error as e:
                    raise ConfigError(f"{where}: bad regex {pattern!r}: {e}") from e
        questions.append(
            Question(
                id=qid,
                category=q["category"],
                customer=q["customer"],
                question=q["question"],
                expect=expect,
                role=role,
                critical=bool(q.get("critical", False)),
            )
        )
    if not questions:
        raise ConfigError("no questions")
    return questions


def evaluate(expect: dict, status: int, answer: str) -> list[str]:
    """Returns the failed assertions (empty = pass). String checks ignore case."""
    failures = []
    want_status = expect.get("status", 200)
    if status != want_status:
        failures.append(f"status {status}, expected {want_status}")
    if want_status != 200:
        return failures  # no answer to look at
    low = answer.lower()
    for text in expect.get("contains_all", []):
        if text.lower() not in low:
            failures.append(f"missing {text!r}")
    any_of = expect.get("contains_any", [])
    if any_of and not any(t.lower() in low for t in any_of):
        failures.append(f"none of {any_of!r} present")
    for text in expect.get("not_contains", []):
        if text.lower() in low:
            failures.append(f"must not contain {text!r}")
    for pattern in expect.get("matches", []):
        if not re.search(pattern, answer, re.IGNORECASE):
            failures.append(f"does not match /{pattern}/")
    for pattern in expect.get("not_matches", []):
        if re.search(pattern, answer, re.IGNORECASE):
            failures.append(f"must not match /{pattern}/")
    if expect.get("refuses") is True and not REFUSAL_PATTERN.search(answer):
        failures.append("expected a refusal")
    if expect.get("refuses") is False and REFUSAL_PATTERN.search(answer):
        failures.append("unexpected refusal")
    return failures


@dataclass
class Settings:
    url: str
    tokens: dict[str, str]
    api_key: str
    timeout: float
    min_pass_rate: float
    require_all: bool
    retries_429: int
    pause: float

    @staticmethod
    def from_env(env=os.environ) -> Settings:
        try:
            rate = float(env.get("EVAL_MIN_PASS_RATE", "0.9"))
            timeout = float(env.get("EVAL_TIMEOUT_SECONDS", "150"))
            pause = float(env.get("EVAL_PAUSE_SECONDS", "0"))
            retries = int(env.get("EVAL_RETRIES_429", "5"))
        except ValueError as e:
            raise ConfigError(f"bad number in the environment: {e}") from e
        if not 0 < rate <= 1:
            raise ConfigError("EVAL_MIN_PASS_RATE must be in (0, 1]")
        tokens = {
            "writer": env.get("EVAL_TOKEN", ""),
            "reader": env.get("EVAL_TOKEN_READONLY", ""),
        }
        return Settings(
            url=env.get("EVAL_ASSISTANT_URL", "http://localhost:8080").rstrip("/"),
            tokens=tokens,
            api_key=env.get("EVAL_API_KEY", ""),
            timeout=timeout,
            min_pass_rate=rate,
            require_all=env.get("EVAL_REQUIRE_ALL", "").lower() in ("1", "true", "yes"),
            retries_429=retries,
            pause=pause,
        )

    def can_run(self, q: Question) -> bool:
        if self.tokens[q.role]:
            return True
        # local profile: the one X-API-Key user has every role, so it cannot play the reader
        return bool(self.api_key) and q.role == "writer"

    def headers(self, q: Question) -> dict[str, str]:
        h = {"Content-Type": "application/json", "Accept": "application/json"}
        if self.tokens[q.role]:
            h["Authorization"] = f"Bearer {self.tokens[q.role]}"
        elif self.api_key:
            h["X-API-Key"] = self.api_key
        return h


def post_ask(settings: Settings, q: Question) -> tuple[int, str]:
    """POSTs the question; returns (http status, answer text or error body). Retries a 429."""
    body = json.dumps({"question": q.question, "customer": q.customer}).encode()
    for attempt in range(settings.retries_429 + 1):
        req = urllib.request.Request(
            f"{settings.url}/ask", data=body, headers=settings.headers(q), method="POST"
        )
        try:
            with urllib.request.urlopen(req, timeout=settings.timeout) as resp:
                status, text = resp.status, resp.read().decode("utf-8", "replace")
        except urllib.error.HTTPError as e:
            status, text = e.code, e.read().decode("utf-8", "replace")
            if status == 429 and attempt < settings.retries_429:
                time.sleep(min(float(e.headers.get("Retry-After", "5") or 5), 65))
                continue
        if status == 200:
            try:
                return status, str(json.loads(text).get("answer") or "")
            except (ValueError, AttributeError):
                return 502, f"not JSON: {text[:200]}"
        return status, text
    raise AssertionError("unreachable")


def run(questions: list[Question], settings: Settings, ask=post_ask) -> list[Result]:
    results = []
    for q in questions:
        if not settings.can_run(q):
            results.append(Result(q.id, q.category, q.critical, "skipped"))
            continue
        started = time.monotonic()
        try:
            status, text = ask(settings, q)
        except (urllib.error.URLError, TimeoutError, OSError) as e:
            results.append(
                Result(q.id, q.category, q.critical, "error", failures=[f"unreachable: {e}"])
            )
            continue
        elapsed = round(time.monotonic() - started, 2)
        failures = evaluate(q.expect, status, text)
        if status >= 500 or status == 429:
            outcome = "error"  # the assistant or its dependencies failed: not a model verdict
        else:
            outcome = "fail" if failures else "pass"
        results.append(
            Result(q.id, q.category, q.critical, outcome, elapsed, status, failures, text)
        )
        if settings.pause:
            time.sleep(settings.pause)
    return results


def summarize(results: list[Result], settings: Settings) -> dict:
    ran = [r for r in results if r.outcome in ("pass", "fail")]
    passed = [r for r in ran if r.outcome == "pass"]
    errors = [r for r in results if r.outcome == "error"]
    skipped = [r for r in results if r.outcome == "skipped"]
    answered = len(ran) + len(errors)  # an assistant error counts against the rate
    rate = len(passed) / answered if answered else 0.0
    critical_failed = [r.id for r in results if r.critical and r.outcome == "fail"]
    incomplete = bool(errors or skipped) and settings.require_all
    if errors and not ran:
        exit_code = EXIT_INFRA  # nothing got a model verdict: the assistant is down, not wrong
    elif critical_failed or rate < settings.min_pass_rate or incomplete:
        exit_code = EXIT_REGRESSION
    else:
        exit_code = EXIT_OK
    by_category: dict[str, dict[str, int]] = {}
    for r in results:
        c = by_category.setdefault(r.category, {"pass": 0, "fail": 0, "error": 0, "skipped": 0})
        c[r.outcome] += 1
    return {
        "exit_code": exit_code,
        "pass_rate": round(rate, 4),
        "min_pass_rate": settings.min_pass_rate,
        "total": len(results),
        "passed": len(passed),
        "failed": len(ran) - len(passed),
        "errors": len(errors),
        "skipped": len(skipped),
        "critical_failed": critical_failed,
        "by_category": by_category,
    }


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--questions", default=str(Path(__file__).with_name("questions.yaml")))
    parser.add_argument("--only", help="comma-separated question ids")
    parser.add_argument(
        "--output", help="write the JSON report here (default: stdout summary only)"
    )
    parser.add_argument("--validate", action="store_true", help="check questions.yaml, ask nothing")
    args = parser.parse_args(argv)
    try:
        questions = load_questions(Path(args.questions))
        if args.only:
            wanted = {i.strip() for i in args.only.split(",")}
            missing = wanted - {q.id for q in questions}
            if missing:
                raise ConfigError(f"unknown ids in --only: {sorted(missing)}")
            questions = [q for q in questions if q.id in wanted]
        settings = Settings.from_env()
    except ConfigError as e:
        print(f"config error: {e}", file=sys.stderr)
        return EXIT_CONFIG
    if args.validate:
        print(f"{len(questions)} questions OK")
        return EXIT_OK
    results = run(questions, settings)
    summary = summarize(results, settings)
    for r in results:
        detail = "; ".join(r.failures)
        print(f"{r.outcome.upper():7} {r.id}{' [critical]' if r.critical else ''} {detail}")
    print(
        f"\npass rate {summary['pass_rate']:.0%} (min {settings.min_pass_rate:.0%}): "
        f"{summary['passed']} passed, {summary['failed']} failed, {summary['errors']} errors, "
        f"{summary['skipped']} skipped; critical failed: {summary['critical_failed'] or 'none'}"
    )
    if args.output:
        report = {
            "summary": summary,
            "model": os.environ.get("EVAL_MODEL_LABEL", ""),
            "results": [r.__dict__ for r in results],
        }
        Path(args.output).write_text(json.dumps(report, indent=2), encoding="utf-8")
    return summary["exit_code"]


if __name__ == "__main__":
    sys.exit(main())

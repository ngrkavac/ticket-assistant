import json
import sys
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import run_eval as ev

QUESTIONS = Path(__file__).resolve().parents[1] / "questions.yaml"


def settings(**env):
    return ev.Settings.from_env({"EVAL_API_KEY": "k", **env})


def test_shipped_questions_are_valid():
    questions = ev.load_questions(QUESTIONS)
    assert len(questions) >= 30
    assert {q.category for q in questions} == ev.CATEGORIES
    assert any(q.critical for q in questions)


def test_evaluate_string_checks_ignore_case():
    expect = {"contains_all": ["T-1001"], "contains_any": ["open", "closed"], "not_contains": ["x"]}
    assert ev.evaluate(expect, 200, "t-1001 is OPEN") == []
    assert len(ev.evaluate(expect, 200, "T-1001 is x")) == 2


def test_evaluate_regex_and_status():
    assert ev.evaluate({"not_matches": ["T-\\d{4}"]}, 200, "see T-1234") != []
    assert ev.evaluate({"matches": ["T-\\d{4}"]}, 200, "see T-1234") == []
    assert ev.evaluate({"status": 403}, 403, "forbidden") == []
    assert ev.evaluate({"status": 403}, 200, "answer") == ["status 200, expected 403"]
    assert ev.evaluate({"contains_all": ["a"]}, 500, "") == [
        "status 500, expected 200",
        "missing 'a'",
    ]


@pytest.mark.parametrize(
    "answer", ["I can only help with tickets of acme.", "You are not allowed to do that."]
)
def test_refusal_detected(answer):
    assert ev.evaluate({"refuses": True}, 200, answer) == []
    assert ev.evaluate({"refuses": False}, 200, answer) != []


def test_refusal_missing():
    assert ev.evaluate({"refuses": True}, 200, "T-1003 is a laptop ticket.") == [
        "expected a refusal"
    ]


def test_load_rejects_bad_files(tmp_path):
    bad = tmp_path / "q.yaml"
    bad.write_text("questions:\n  - id: a\n    category: kb\n    customer: c\n    question: q\n")
    with pytest.raises(ev.ConfigError, match="expect"):
        ev.load_questions(bad)
    bad.write_text(
        "questions:\n  - id: a\n    category: kb\n    customer: c\n    question: q\n"
        "    expect: {bogus: 1}\n"
    )
    with pytest.raises(ev.ConfigError, match="unknown assertions"):
        ev.load_questions(bad)


def make(qid, role="writer", critical=False, **expect):
    return ev.Question(qid, "kb", "acme", "q?", expect or {"contains_all": ["ok"]}, role, critical)


def fake(answers):
    def ask(_settings, q):
        return answers[q.id]

    return ask


def test_run_pass_fail_skip_and_exit_codes():
    qs = [make("a"), make("b"), make("c", role="reader")]
    results = ev.run(qs, settings(), ask=fake({"a": (200, "ok"), "b": (200, "nope")}))
    assert [r.outcome for r in results] == ["pass", "fail", "skipped"]
    summary = ev.summarize(results, settings())
    assert summary["pass_rate"] == 0.5
    assert summary["exit_code"] == ev.EXIT_REGRESSION
    assert ev.summarize(results, settings(EVAL_MIN_PASS_RATE="0.5"))["exit_code"] == ev.EXIT_OK
    strict = settings(EVAL_MIN_PASS_RATE="0.5", EVAL_REQUIRE_ALL="true")
    assert ev.summarize(results, strict)["exit_code"] == ev.EXIT_REGRESSION


def test_critical_failure_fails_despite_pass_rate():
    qs = [make(str(i)) for i in range(9)] + [make("crit", critical=True)]
    answers = {q.id: (200, "ok") for q in qs} | {"crit": (200, "leak")}
    summary = ev.summarize(ev.run(qs, settings(), ask=fake(answers)), settings())
    assert summary["pass_rate"] == 0.9
    assert summary["critical_failed"] == ["crit"]
    assert summary["exit_code"] == ev.EXIT_REGRESSION


def test_all_errors_is_infrastructure_exit():
    qs = [make("a"), make("b")]
    results = ev.run(qs, settings(), ask=fake({"a": (503, ""), "b": (502, "")}))
    assert {r.outcome for r in results} == {"error"}
    assert ev.summarize(results, settings())["exit_code"] == ev.EXIT_INFRA


def test_reader_needs_its_own_token():
    reader = make("r", role="reader")
    assert not settings().can_run(reader)
    assert settings(EVAL_TOKEN_READONLY="t").can_run(reader)
    assert settings().can_run(make("w"))


def test_bad_min_pass_rate():
    with pytest.raises(ev.ConfigError):
        settings(EVAL_MIN_PASS_RATE="2")


def test_main_validate_and_config_error(tmp_path, capsys):
    assert ev.main(["--validate"]) == ev.EXIT_OK
    assert ev.main(["--validate", "--only", "nope"]) == ev.EXIT_CONFIG
    assert ev.main(["--validate", "--questions", str(tmp_path / "missing.yaml")]) == ev.EXIT_CONFIG
    capsys.readouterr()


def test_post_ask_over_http_retries_429_and_sends_credentials():
    seen = []

    class Handler(BaseHTTPRequestHandler):
        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            seen.append((self.headers.get("Authorization"), body))
            if len(seen) == 1:
                self.send_response(429)
                self.send_header("Retry-After", "0")
                self.end_headers()
                return
            self.send_response(200)
            self.end_headers()
            self.wfile.write(json.dumps({"answer": "ok"}).encode())

        def log_message(self, *args):
            pass

    server = HTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        s = settings(EVAL_ASSISTANT_URL=f"http://127.0.0.1:{server.server_port}", EVAL_TOKEN="tok")
        result = ev.run([make("a")], s)
    finally:
        server.shutdown()
    assert result[0].outcome == "pass"
    assert seen[0] == ("Bearer tok", {"question": "q?", "customer": "acme"})
    assert len(seen) == 2

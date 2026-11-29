// k6 load test for POST /ask (T6.4). See perf/README.md for how to run it against staging.
//
// The test runs in steps (STEPS, e.g. 1,2,4,8 concurrent askers, STEP_DURATION each) so that the
// results show where latency and busy-rejections start to grow: the highest step that still
// passes its thresholds is the maximum sustainable load for the Ollama capacity under test.
//
// The per-user rate limit (RATE_LIMIT_ASKS_PER_MINUTE, A11) must not decide the result. Each ask
// goes to the next user in round robin, and every virtual user waits long enough that no user
// exceeds RATE_LIMIT * PACING_FACTOR asks per minute. With too few users this pacing lowers the
// load (setup() warns). 429 answers are counted separately: "rate limited" (the user's own limit,
// must be 0) and "busy" (the assistant's concurrency cap, a capacity signal). Neither is an error.

import http from 'k6/http';
import { check, sleep } from 'k6';
import exec from 'k6/execution';
import { SharedArray } from 'k6/data';
import { Counter, Rate, Trend } from 'k6/metrics';

const BASE_URL = (__ENV.BASE_URL || 'http://localhost:8080').replace(/\/+$/, '');
const USERS_FILE = __ENV.USERS_FILE || 'users.json';
const TOKEN_URL = __ENV.TOKEN_URL || '';
const CLIENT_ID = __ENV.CLIENT_ID || '';
const CLIENT_SECRET = __ENV.CLIENT_SECRET || '';
const STEPS = (__ENV.STEPS || '1,2,4,8').split(',').map((s) => parseInt(s.trim(), 10));
const STEP_DURATION = __ENV.STEP_DURATION || '5m';
const RATE_LIMIT = parseInt(__ENV.RATE_LIMIT || '20', 10); // asks per user per minute
const PACING_FACTOR = parseFloat(__ENV.PACING_FACTOR || '0.8');
const REQUEST_TIMEOUT = __ENV.REQUEST_TIMEOUT || '120s';
const ASK_P95_MS = parseInt(__ENV.ASK_P95_MS || '60000', 10);
const MAX_ERROR_RATE = parseFloat(__ENV.MAX_ERROR_RATE || '0.02');
const MAX_BUSY_RATE = parseFloat(__ENV.MAX_BUSY_RATE || '0.05');
const SUMMARY_FILE = __ENV.SUMMARY_FILE || 'results/summary.json';

const users = new SharedArray('users', () => JSON.parse(open(USERS_FILE)));

// Latency of answered asks only (HTTP 200), in ms.
const askDuration = new Trend('ask_duration', true);
const askOk = new Counter('ask_ok');
// 429 because the user used up the per-user limit: the test is then invalid, so it is a threshold.
const askRateLimited = new Counter('ask_rate_limited');
// 429 because the assistant is at max-concurrent-requests: a capacity signal, not an error.
const askBusy = new Counter('ask_busy');
const askBusyRate = new Rate('ask_busy_rate');
// Everything that is neither 200 nor 429: 401/403, 5xx, timeouts.
const askErrorRate = new Rate('ask_error_rate');
const askErrors = new Counter('ask_errors');
const tokenFailures = new Counter('token_failures');

const QUESTIONS = [
  'My VPN keeps dropping, what should I try?',
  'How do I reset my password?',
  'What open tickets do we have, and how do I fix the first one?',
  'Summarize the status of our most recent ticket.',
  'My laptop is very slow after the latest update. What can I do?',
];

function stepTag(n) {
  return `${n}vu`;
}

function toSeconds(d) {
  const m = /^(\d+)(s|m|h)$/.exec(d);
  if (!m) {
    throw new Error(`Duration must look like 30s, 5m or 1h: ${d}`);
  }
  return parseInt(m[1], 10) * { s: 1, m: 60, h: 3600 }[m[2]];
}

function buildScenarios() {
  const scenarios = {};
  let start = 0; // seconds
  for (const n of STEPS) {
    scenarios[`step_${stepTag(n)}`] = {
      executor: 'constant-vus',
      vus: n,
      duration: STEP_DURATION,
      startTime: `${start}s`,
      // lets asks that are in flight at the end of a step finish (an answer can take minutes)
      gracefulStop: REQUEST_TIMEOUT,
      tags: { step: stepTag(n) },
      env: { STEP_VUS: String(n) },
    };
    // the gap lets the in-flight asks and the per-user buckets settle before the next step
    start += toSeconds(STEP_DURATION) + toSeconds(REQUEST_TIMEOUT) + 30;
  }
  return scenarios;
}

function buildThresholds() {
  const t = {
    checks: ['rate>0.98'],
    ask_rate_limited: ['count==0'],
    token_failures: ['count==0'],
  };
  for (const n of STEPS) {
    const s = `{step:${stepTag(n)}}`;
    t[`ask_duration${s}`] = [`p(95)<${ASK_P95_MS}`];
    t[`ask_error_rate${s}`] = [`rate<${MAX_ERROR_RATE}`];
    t[`ask_busy_rate${s}`] = [`rate<${MAX_BUSY_RATE}`];
    // no limit: only so that k6 keeps these per step for the summary
    t[`ask_ok${s}`] = ['count>=0'];
    t[`ask_busy${s}`] = ['count>=0'];
    t[`ask_errors${s}`] = ['count>=0'];
  }
  return t;
}

export const options = {
  scenarios: buildScenarios(),
  thresholds: buildThresholds(),
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'max'],
};

export function setup() {
  if (users.length === 0) {
    throw new Error(`${USERS_FILE} has no users`);
  }
  if (users.some((u) => !u.customer)) {
    throw new Error('Every user needs a "customer" it may ask about');
  }
  if (users.some((u) => !u.token && !(u.username && u.password))) {
    throw new Error('Every user needs either "token" or "username" and "password"');
  }
  if (users.some((u) => !u.token) && !(TOKEN_URL && CLIENT_ID)) {
    throw new Error('Users with a password need TOKEN_URL and CLIENT_ID');
  }
  const maxVus = Math.max(...STEPS);
  if (users.length < maxVus) {
    console.warn(
      `${users.length} users for up to ${maxVus} concurrent askers: asks are slowed down to stay ` +
        'under the per-user limit, so the largest steps measure less load than their name says.'
    );
  }
}

// Per VU: access tokens by user index.
const tokens = {};

function tokenFor(index) {
  const user = users[index];
  if (user.token) {
    return user.token;
  }
  const cached = tokens[index];
  if (cached && cached.expires > Date.now() + 30000) {
    return cached.value;
  }
  const form = {
    grant_type: 'password',
    client_id: CLIENT_ID,
    username: user.username,
    password: user.password,
  };
  if (CLIENT_SECRET) {
    form.client_secret = CLIENT_SECRET;
  }
  const res = http.post(TOKEN_URL, form, { tags: { name: 'token' } });
  if (res.status !== 200) {
    tokenFailures.add(1);
    return null;
  }
  const body = res.json();
  tokens[index] = {
    value: body.access_token,
    expires: Date.now() + (body.expires_in || 60) * 1000,
  };
  return tokens[index].value;
}

function safeJson(res, key) {
  try {
    return res.json(key);
  } catch (e) {
    return null;
  }
}

// The rate limit and the concurrency cap are both 429; their problem details differ.
function tooManyQuestions(res) {
  const detail = safeJson(res, 'detail');
  return typeof detail === 'string' && detail.includes('too many questions');
}

function retryAfterSeconds(res) {
  const v = parseInt(res.headers['Retry-After'] || '', 10);
  return Number.isFinite(v) ? v : 5;
}

export default function () {
  const stepVus = parseInt(__ENV.STEP_VUS || '1', 10);
  // Round robin over the users, per scenario, so that every user gets the same load whatever the
  // number of VUs is.
  const index = exec.scenario.iterationInTest % users.length;
  const user = users[index];
  const token = tokenFor(index);
  if (token === null) {
    sleep(5);
    return;
  }

  const question = QUESTIONS[Math.floor(Math.random() * QUESTIONS.length)];
  const res = http.post(
    `${BASE_URL}/ask`,
    JSON.stringify({ question, customer: user.customer }),
    {
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${token}` },
      timeout: REQUEST_TIMEOUT,
      tags: { name: 'POST /ask' },
    }
  );

  const ok = res.status === 200;
  const limited = res.status === 429 && tooManyQuestions(res);
  const busy = res.status === 429 && !limited;
  askBusyRate.add(busy);
  askErrorRate.add(!ok && res.status !== 429);
  if (ok) {
    askOk.add(1);
    askDuration.add(res.timings.duration);
  } else if (limited) {
    askRateLimited.add(1);
  } else if (busy) {
    askBusy.add(1);
  } else {
    askErrors.add(1);
  }
  check(res, {
    'answered (200) or rejected with 429': (r) => r.status === 200 || r.status === 429,
    'answer present': (r) => r.status !== 200 || !!safeJson(r, 'answer'),
  });

  // Pace: the users together may ask at most users * RATE_LIMIT * PACING_FACTOR a minute, and
  // stepVus askers share that, so one iteration of one VU takes at least this long.
  const minIterationSeconds = (stepVus * 60) / (users.length * RATE_LIMIT * PACING_FACTOR);
  let wait = minIterationSeconds - res.timings.duration / 1000;
  if (res.status === 429) {
    wait = Math.max(wait, retryAfterSeconds(res));
  }
  if (wait > 0) {
    sleep(wait);
  }
}

function count(data, name) {
  const m = data.metrics[name];
  return m && m.values ? m.values.count : 0;
}

function sec(ms) {
  return ms === undefined ? 'n/a' : (ms / 1000).toFixed(1);
}

export function handleSummary(data) {
  const lines = [];
  lines.push(`Base URL ${BASE_URL}, steps ${STEPS.join(',')} x ${STEP_DURATION}, ${users.length} users`);
  lines.push('step | ok | busy 429 | errors | p50 s | p95 s | max s | ok/min');
  const minutes = toSeconds(STEP_DURATION) / 60;
  for (const n of STEPS) {
    const s = `{step:${stepTag(n)}}`;
    const ok = count(data, `ask_ok${s}`);
    const d = (data.metrics[`ask_duration${s}`] || {}).values || {};
    lines.push(
      [
        `${n} VU`,
        ok,
        count(data, `ask_busy${s}`),
        count(data, `ask_errors${s}`),
        sec(d.med),
        sec(d['p(95)']),
        sec(d.max),
        (ok / minutes).toFixed(1),
      ].join(' | ')
    );
  }
  lines.push(`rate limited (must be 0): ${count(data, 'ask_rate_limited')}`);
  lines.push(`token failures (must be 0): ${count(data, 'token_failures')}`);
  const out = { stdout: lines.join('\n') + '\n' };
  out[SUMMARY_FILE] = JSON.stringify(data, null, 2);
  return out;
}

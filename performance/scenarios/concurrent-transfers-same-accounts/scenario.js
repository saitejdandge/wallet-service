// Scenario: many users send money from the same sender account to the same receiver account.
//
// Every transfer needs the database row lock of both accounts, so the transfers have to wait
// for each other. This measures how much that waiting costs.
//
// Run it with performance/run.sh, which sets these environment variables:
//   BASE_URL         where the wallet-service runs
//   USERS            users sending money at the same time
//   DURATION         how long the test runs, e.g. 60s
//   INITIAL_AMOUNT   money in the sender account at the start
//   TRANSFER_AMOUNT  money in each transfer
//   RUN_ID           makes the account names unique for this run

import http from 'k6/http';
import crypto from 'k6/crypto';
import { check } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://localhost:8080';
const USERS = parseInt(__ENV.USERS || '100');
const DURATION = __ENV.DURATION || '60s';
const INITIAL_AMOUNT = parseInt(__ENV.INITIAL_AMOUNT || '1000000');
const TRANSFER_AMOUNT = parseInt(__ENV.TRANSFER_AMOUNT || '1');
const RUN_ID = __ENV.RUN_ID || `${Date.now()}`;

const JSON_HEADERS = { headers: { 'Content-Type': 'application/json' } };

// 202 Accepted is the only successful answer for a transfer
http.setResponseCallback(http.expectedStatuses(202));

const transfersAccepted = new Counter('transfers_accepted');
const transfersRefused = new Counter('transfers_refused');

export const options = {
  scenarios: {
    concurrent_transfers: { executor: 'constant-vus', vus: USERS, duration: DURATION },
  },
  summaryTrendStats: ['avg', 'med', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    http_req_failed: ['rate<0.01'],
    http_req_duration: ['p(95)<1000'],
  },
};

function createAccount(name, amount) {
  const response = http.post(
    `${BASE_URL}/accounts`,
    JSON.stringify({ name: name, amount: amount }),
    // creating an account answers 201, so it is not counted as a failed request
    { ...JSON_HEADERS, responseCallback: http.expectedStatuses(201) },
  );
  if (response.status !== 201) {
    throw new Error(`could not create account ${name}: ${response.status} ${response.body}`);
  }
  return response.json('accountId');
}

// Each new transfer needs a new key. A retry of that transfer must reuse this same key.
function idempotencyKey() {
  const digest = crypto.sha256(`${RUN_ID}:${__VU}:${__ITER}`, 'hex');
  return `${digest.slice(0, 8)}-${digest.slice(8, 12)}-4${digest.slice(13, 16)}-8${digest.slice(17, 20)}-${digest.slice(20, 32)}`;
}

// runs once before the load
export function setup() {
  return {
    senderId: createAccount(`perf-sender-${RUN_ID}`, INITIAL_AMOUNT),
    receiverId: createAccount(`perf-receiver-${RUN_ID}`, 0),
  };
}

// runs again and again for every user
export default function (accounts) {
  const response = http.post(
    `${BASE_URL}/accounts/transfer`,
    JSON.stringify({
      senderId: accounts.senderId,
      receiverId: accounts.receiverId,
      amount: TRANSFER_AMOUNT,
    }),
    {
      headers: {
        ...JSON_HEADERS.headers,
        'Idempotency-Key': idempotencyKey(),
      },
    },
  );

  check(response, { 'transfer accepted': (r) => r.status === 202 });

  if (response.status === 202) {
    transfersAccepted.add(1);
  } else if (response.status === 422) {
    transfersRefused.add(1);
  }
}

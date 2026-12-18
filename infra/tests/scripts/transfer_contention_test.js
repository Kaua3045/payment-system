import http from "k6/http";
import { check } from "k6";
import exec from "k6/execution";
import { Counter, Rate, Trend } from "k6/metrics";
import { uuidv4 } from "https://jslib.k6.io/k6-utils/1.2.0/index.js";

import { getBaseUrl } from "./environments.js";
import { createFundedAccounts } from "./transfer_test_data.js";
// import { reconcile } from "./reconciliation.js";

const BASE_URL = getBaseUrl();

const SCENARIO = __ENV.SCENARIO || "crossed"; // crossed | hot_source | hot_destination
const RATE = parseInt(__ENV.RATE || "200");
const DURATION = __ENV.DURATION || "3m";
const HOT_ACCOUNTS = parseInt(__ENV.HOT_ACCOUNTS || "5"); // hot_source / hot_destination
const PAIRS = parseInt(__ENV.PAIRS || "5");               // crossed
const AMOUNT = "1.00";

const transferDuration = new Trend("transfer_duration", true);
const transferErrorRate = new Rate("transfer_errors");
const transferSuccessCount = new Counter("transfer_success_count");
const transfer5xxCount = new Counter("transfer_5xx_count");
const transfer422Count = new Counter("transfer_422_count");

export const options = {
    setupTimeout: "10m",
    scenarios: {
        contention: {
            executor: "constant-arrival-rate",
            rate: RATE,
            timeUnit: "1s",
            duration: DURATION,
            preAllocatedVUs: 500,
            maxVUs: 800,
            gracefulStop: "30s",
        },
    },
    summaryTrendStats: ["avg", "p(50)", "p(95)", "p(99)", "min", "max", "count"],
    thresholds: {
        transfer_errors: ["rate<0.01"],
        transfer_5xx_count: ["count==0"],
        transfer_422_count: ["count==0"],
        dropped_iterations: ["count==0"],
        "http_req_duration{name:transfer}": ["p(95)<500"],
        // reconciliation_violations: ["count==0"],
    },
};

export function setup() {
    return { accounts: createFundedAccounts(1000) };
}

const randomInt = (n) => Math.floor(Math.random() * n);

function select(accounts) {
    const i = exec.scenario.iterationInTest;

    if (SCENARIO === "crossed") {
        // pares fixos (A,B): metade das requisições vai A->B, metade B->A, ao mesmo tempo
        const p = randomInt(PAIRS);
        const a = accounts[2 * p];
        const b = accounts[2 * p + 1];
        return Math.random() < 0.5 ? { from: a, to: b } : { from: b, to: a };
    }

    const others = accounts.slice(HOT_ACCOUNTS);

    if (SCENARIO === "hot_source") {
        // poucas origens recebem todo o tráfego
        return { from: accounts[i % HOT_ACCOUNTS], to: others[randomInt(others.length)] };
    }

    // hot_destination: origens espalhadas, poucos destinos recebem tudo
    return { from: others[i % others.length], to: accounts[randomInt(HOT_ACCOUNTS)] };
}

export default function (data) {
    const { from, to } = select(data.accounts);

    const res = http.post(
        `${BASE_URL}/v1/transactions`,
        JSON.stringify({
            from_account_id: from.accountId,
            pix_key: to.email,
            pix_key_type: "EMAIL",
            amount: AMOUNT,
        }),
        {
            headers: { "Content-Type": "application/json", "x-idempotency-key": uuidv4() },
            tags: { name: "transfer" },
        }
    );

    transferDuration.add(res.timings.duration);
    if (res.status === 201) transferSuccessCount.add(1);
    if (res.status === 422) transfer422Count.add(1);
    if (res.status >= 500) {
        transfer5xxCount.add(1);
        if (exec.scenario.iterationInTest < 5000) {
            console.error(`status=${res.status} body=${res.body}`);
        }
    }

    transferErrorRate.add(!check(res, { "transfer ok": (r) => r.status === 201 }));
}

// export function teardown() {
//     reconcile(BASE_URL);
// }
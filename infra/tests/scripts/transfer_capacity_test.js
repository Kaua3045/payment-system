import http from "k6/http";
import {check} from "k6";
import exec from "k6/execution";
import {Counter, Rate, Trend} from "k6/metrics";
import {uuidv4} from "https://jslib.k6.io/k6-utils/1.2.0/index.js";

import {getBaseUrl} from "./environments.js";
import {createFundedAccounts} from "./transfer_test_data.js";

const PROFILE = __ENV.PROFILE || "ramp";
const RATE = parseInt(__ENV.RATE || "450");
const DURATION = __ENV.DURATION || "10m";

const BASE_URL = getBaseUrl();

const transferDuration = new Trend("transfer_duration", true);
const transferErrorRate = new Rate("transfer_errors");
const transferSuccessCount = new Counter("transfer_success_count");

const transferInsufficient422Rate = new Rate("transfer_insufficient_422_rate");
const transferInsufficient422Count = new Counter("transfer_insufficient_422_count");
const manualReviewCount = new Counter("transfer_manual_review_count");

const transfer5xxRate = new Rate("transfer_5xx_rate");
const transfer5xxCount = new Counter("transfer_5xx_count");

// qualquer 409 agora indica bug (não existe mais lock otimista)
const transfer409Count = new Counter("transfer_409_count");

const transfer_capacity = {
    executor: "ramping-arrival-rate",
    startRate: 10,
    timeUnit: "1s",
    preAllocatedVUs: 300,
    maxVUs: 800,
    stages: [
        {duration: "30s", target: 100},
        {duration: "1m", target: 100},
        {duration: "30s", target: 200},
        {duration: "1m", target: 200},
        // { duration: "30s", target: 300 },
        {duration: "1m", target: 300},
        // { duration: "30s", target: 400 },
        {duration: "2m", target: 400},
        {duration: "30s", target: 500},
        {duration: "2m", target: 500},
    ],
    gracefulStop: "30s",
};

const sustainedScenario = {
    executor: "ramping-arrival-rate",
    startRate: 20,
    timeUnit: "1s",
    preAllocatedVUs: 500,
    maxVUs: 800,
    stages: [
        { duration: "1m", target: 100 },
        { duration: "1m", target: 200 },
        { duration: "1m", target: RATE },
        { duration: DURATION, target: RATE },
    ],
    gracefulStop: "30s",
};

const stepScenario = {
    executor: "ramping-arrival-rate",
    startRate: 20,
    timeUnit: "1s",
    preAllocatedVUs: 200,
    maxVUs: 500,
    stages: [
        { duration: "2m", target: 300 },
        { duration: "1m", target: 400 },
        { duration: "3m", target: 400 },
        { duration: "1m", target: 500 },
        { duration: "3m", target: 500 },
        { duration: "1m", target: 600 },
        { duration: "3m", target: 600 },
    ],
    gracefulStop: "30s",
};

const scenariosFunction = (scenario) => {
    if (scenario === "sustained") {
        return { sustained: sustainedScenario };
    } else if (scenario === "step") {
        return { step: stepScenario };
    } else {
        return { capacity: transfer_capacity };
    }
};

export const options = {
    setupTimeout: "10m",

    scenarios: scenariosFunction(PROFILE),

    // scenarios: PROFILE === "sustained"
    //     ? {sustained: sustainedScenario}
    //     : {capacity: transfer_capacity},

    summaryTrendStats: ["avg", "p(50)", "p(95)", "p(99)", "min", "max", "count"],

    thresholds: {
        transfer_errors: ["rate<0.01"],

        // se dropar iteração, o sistema não aguentou a taxa pedida
        // o teste se interrompe no primeiro degrau que não aguenta
        dropped_iterations: [{ threshold: "count<100", abortOnFail: true }],
        transfer_5xx_count: [{ threshold: "count<20", abortOnFail: true }],

        "http_req_failed{name:transfer}": ["rate<0.01"],
        "http_req_duration{name:transfer}": ["p(95)<500"],
        transfer_duration: ["p(95)<500"],

        transfer_5xx_rate: ["rate<0.005"],
        transfer_insufficient_422_rate: ["rate<0.01"],
        transfer_409_count: ["count==0"],
    },
};

export function setup() {
    return {accounts: createFundedAccounts(4000)};
}

function selectAccounts(accounts) {
    // contador global: distribui uniformemente, sem concentrar em poucas contas
    const i = exec.scenario.iterationInTest;
    const fromIndex = i % accounts.length;
    const toIndex = (fromIndex + 1 + Math.floor(Math.random() * (accounts.length - 1))) % accounts.length;

    return {from: accounts[fromIndex], to: accounts[toIndex]};
}

function recordMetrics(res) {
    const is422 = res.status === 422;
    const is5xx = res.status >= 500;

    transferInsufficient422Rate.add(is422);
    if (is422) transferInsufficient422Count.add(1);

    transfer5xxRate.add(is5xx);
    if (is5xx) transfer5xxCount.add(1);

    if (res.status === 409) transfer409Count.add(1);
    if (res.status === 201) transferSuccessCount.add(1);
}

export default function (data) {
    const {from, to} = selectAccounts(data.accounts);

    const res = http.post(
        `${BASE_URL}/v1/transactions`,
        JSON.stringify({
            from_account_id: from.accountId,
            pix_key: to.email,
            pix_key_type: "EMAIL",
            amount: "10.00",
        }),
        {
            headers: {
                "Content-Type": "application/json",
                "x-idempotency-key": uuidv4(),
            },
            tags: {name: "transfer"},
        }
    );

    if (res.status === 500 && res.body.includes("manual review")) {
        manualReviewCount.add(1);
    } else if (res.status >= 500) {
        console.error(`status=${res.status} body=${res.body}`);
    }

    transferDuration.add(res.timings.duration);
    recordMetrics(res);

    const ok = check(res, {"transfer ok": (r) => r.status === 201});
    transferErrorRate.add(!ok);
}
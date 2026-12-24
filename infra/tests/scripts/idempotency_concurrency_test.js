import http from "k6/http";
import exec from "k6/execution";
import { Counter } from "k6/metrics";

import { getBaseUrl } from "./environments.js";
import { createFundedAccounts } from "./transfer_test_data.js";

const BASE_URL = getBaseUrl();

const KEYS = parseInt(__ENV.KEYS || "100");         // chaves distintas
const ATTEMPTS = parseInt(__ENV.ATTEMPTS || "20");  // requisições simultâneas por chave
const VUS = parseInt(__ENV.VUS || "10");            // chaves em paralelo
const STRICT = __ENV.STRICT === "true";             // exige 422 ao reusar a chave com outro corpo
const AMOUNT = "1.00";
const ALLOWED = new Set([200, 201, 409]);           // sucesso, replay ou "em processamento"
const LOG_LIMIT = 20;

const idem5xx = new Counter("idem_5xx");
const idemStatus0 = new Counter("idem_status_0");
const idemUnexpected = new Counter("idem_unexpected_status");
const idemBodyMismatch = new Counter("idem_body_mismatch");
const idemNoSuccess = new Counter("idem_key_without_success");
const idemReplayFailed = new Counter("idem_replay_failed");
const idemReuseNotRejected = new Counter("idem_reuse_not_rejected");

export const options = {
    setupTimeout: "10m",
    // sem isso o k6 limita a 6 requisições simultâneas por host dentro do batch
    batch: ATTEMPTS,
    batchPerHost: ATTEMPTS,
    scenarios: {
        idempotency: {
            executor: "shared-iterations",
            vus: VUS,
            iterations: KEYS,
            maxDuration: "10m",
        },
    },
    thresholds: {
        idem_5xx: ["count==0"],
        idem_status_0: ["count==0"],
        idem_unexpected_status: ["count==0"],
        idem_body_mismatch: ["count==0"],
        idem_key_without_success: ["count==0"],
        idem_replay_failed: ["count==0"],
        idem_reuse_not_rejected: ["count==0"],
    },
};

function randomHex(n) {
    let s = "";
    while (s.length < n) s += Math.floor(Math.random() * 16).toString(16);
    return s;
}

// UUID válido com um prefixo reconhecível (o tag), para o script de SQL achar as chaves
function makeKey(tag, i) {
    return `${tag}-0000-4000-8000-${i.toString(16).padStart(12, "0")}`;
}

export function setup() {
    const tag = randomHex(8);
    const accounts = createFundedAccounts(KEYS * 2); // origem e destino exclusivos por chave
    const keys = Array.from({ length: KEYS }, (_, i) => makeKey(tag, i));
    console.log(`IDEMPOTENCY_TAG=${tag} KEYS=${KEYS} ATTEMPTS=${ATTEMPTS}`);
    return { tag, accounts, keys };
}

let logged = 0;
function logError(message) {
    if (logged++ < LOG_LIMIT) console.error(message);
}

function classify(r, key) {
    if (r.status === 0) {
        idemStatus0.add(1);
        logError(`status=0 key=${key} error=${r.error}`);
    } else if (r.status >= 500) {
        idem5xx.add(1);
        logError(`status=${r.status} key=${key} body=${r.body}`);
    } else if (!ALLOWED.has(r.status)) {
        idemUnexpected.add(1);
        logError(`unexpected status=${r.status} key=${key} body=${r.body}`);
    }
}

export default function (data) {
    const i = exec.scenario.iterationInTest; // 0..KEYS-1
    const key = data.keys[i];
    const from = data.accounts[i];
    const to = data.accounts[KEYS + i];
    const url = `${BASE_URL}/v1/transactions`;

    http.setResponseCallback(http.expectedStatuses(200, 201, 409, 422));

    const body = (amount) =>
        JSON.stringify({
            from_account_id: from.accountId,
            pix_key: to.email,
            pix_key_type: "EMAIL",
            amount,
        });
    const params = {
        headers: { "Content-Type": "application/json", "x-idempotency-key": key },
        tags: { name: "idem" },
    };

    // 1) rajada: a mesma chave e o mesmo corpo, todas ao mesmo tempo
    const payload = body(AMOUNT);
    const responses = http.batch(
        Array.from({ length: ATTEMPTS }, () => ["POST", url, payload, params])
    );

    const successBodies = new Set();
    for (const r of responses) {
        classify(r, key);
        if (r.status >= 200 && r.status < 300) successBodies.add(r.body);
    }
    if (successBodies.size === 0) idemNoSuccess.add(1);   // ninguém concluiu
    if (successBodies.size > 1) {
        idemBodyMismatch.add(1);                           // replay diferente do original
        logError(`bodies diferentes para key=${key}: ${[...successBodies].join(" | ")}`);
    }

    // 2) replay em sequência, depois que a primeira terminou: mesma resposta
    const replay = http.post(url, payload, params);
    const first = [...successBodies][0];
    const replayOk = replay.status >= 200 && replay.status < 300 &&
        (first === undefined || replay.body === first);
    if (!replayOk) {
        idemReplayFailed.add(1);
        logError(`replay inválido key=${key} status=${replay.status} body=${replay.body}`);
    }

    // 3) opcional: a mesma chave com outro corpo deve ser rejeitada (422)
    if (STRICT) {
        const reuse = http.post(url, body("2.00"), params);
        if (reuse.status !== 422) idemReuseNotRejected.add(1);
    }
}

export function teardown(data) {
    console.log(`Agora confira o banco: ./verify_idempotency.sh ${data.tag} ${KEYS}`);
}
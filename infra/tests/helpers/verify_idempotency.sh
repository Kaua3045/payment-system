#!/usr/bin/env bash
# uso: ./verify_idempotency.sh <TAG> <KEYS>
set -euo pipefail
TAG="${1:?informe o tag impresso pelo k6}"
KEYS="${2:?informe o numero de chaves}"

OUT=$(docker exec -i payment-system-db psql -q -U postgres -d payment-system \
  -tA -F',' -v ON_ERROR_STOP=1 -v tag="${TAG}-%" -v keys="${KEYS}" <<'SQL'
WITH tagged AS (
  SELECT id, idempotency_key
  FROM transactions
  WHERE idempotency_key::text LIKE :'tag'
)
SELECT 'transactions_vs_expected_keys', ABS((SELECT COUNT(*) FROM tagged) - :'keys'::bigint)
UNION ALL
SELECT 'keys_with_more_than_one_transaction', COUNT(*) FROM (
  SELECT idempotency_key FROM tagged GROUP BY idempotency_key HAVING COUNT(*) > 1) q
UNION ALL
SELECT 'transactions_without_two_balanced_entries', COUNT(*) FROM (
  SELECT t.id FROM tagged t
  LEFT JOIN ledger_entries e ON e.transaction_id = t.id
  GROUP BY t.id
  HAVING COUNT(e.transaction_id) <> 2 OR SUM(e.amount) <> 0) q
UNION ALL
SELECT 'source_accounts_debited_more_than_once', COUNT(*) FROM (
  SELECT e.account_id FROM ledger_entries e JOIN tagged t ON t.id = e.transaction_id
  WHERE e.type = 'DEBIT' GROUP BY e.account_id HAVING COUNT(*) <> 1) q
UNION ALL
SELECT 'snapshot_vs_entries', COUNT(*) FROM (
  SELECT account_id
  FROM ledger_snapshots s
  FULL JOIN (SELECT account_id, SUM(amount) AS calc FROM ledger_entries GROUP BY account_id) x
       USING (account_id)
  WHERE COALESCE(s.balance, 0) <> COALESCE(x.calc, 0)) q;
SQL
)

echo "$OUT"
echo "$OUT" | awk -F',' '$2 > 0 { bad = 1 } END { exit bad }'
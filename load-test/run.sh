#!/usr/bin/env bash
# Measures how fast payouts are accepted and how fast they are finished.
# Usage: load-test/run.sh api | workers "<workers per bank>:<bank latency>" ...
# It uses its own MySQL and Kafka containers and deletes them afterwards.
set -euo pipefail
cd "$(dirname "$0")/.."

PAYOUTS=${PAYOUTS:-2000}
WARM_UP=${WARM_UP:-500}
JAR=${JAR:-build/libs/payout-engine-0.0.1-SNAPSHOT.jar}
JAVA=${JAVA:-java} # needs Java 25
LOG=${LOG:-build/load-test.log}
APP=

compose() { docker compose -p payout-load-test "$@"; }
sql() { compose exec -T -e MYSQL_PWD=root mysql mysql -uroot payout_engine -N -e "$1"; }
now() { perl -MTime::HiRes=time -e 'printf "%.3f", time'; }
stop_app() { if [ -n "$APP" ]; then kill "$APP" 2>/dev/null || true; wait "$APP" 2>/dev/null || true; APP=; fi; }
trap 'stop_app; compose down -v >/dev/null 2>&1' EXIT

start_app() {
	env MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,metrics "$@" "$JAVA" -jar "$JAR" >"$LOG" 2>&1 &
	APP=$!
	until curl -sf localhost:8080/actuator/health >/dev/null; do
		kill -0 "$APP" || { tail -20 "$LOG"; exit 1; }
		sleep 0.3
	done
}

add_accounts() {
	sql "SET SESSION cte_max_recursion_depth = 100000;
		INSERT IGNORE INTO accounts (id, name, balance_kobo)
		WITH RECURSIVE n AS (SELECT 1 AS i UNION ALL SELECT i + 1 FROM n WHERE i < 999)
		SELECT i, 'load', 1000000000000 FROM n"
}

# Adds payouts the way the API does, all at once, spread over 999 accounts and 5 banks.
add_payouts() {
	sql "SET SESSION cte_max_recursion_depth = 100000;
		START TRANSACTION;
		INSERT INTO payouts (idempotency_key, account_id, amount_kobo, bank_code, bank_account_number, status, next_attempt_at)
		WITH RECURSIVE n AS (SELECT 1 AS i UNION ALL SELECT i + 1 FROM n WHERE i < $1)
		SELECT CONCAT('$2-', i), 1 + i % 999, 100, ELT(1 + i % 5, '058', '044', '057', '011', '033'), '0000000000',
			'PENDING', NOW(6) + INTERVAL 10 MINUTE FROM n;
		UPDATE accounts a JOIN (SELECT account_id, SUM(amount_kobo) held FROM payouts WHERE status = 'PENDING' GROUP BY account_id) p
			ON p.account_id = a.id SET a.held_kobo = p.held;
		INSERT INTO outbox (topic, message_key, payload)
		SELECT 'payout-requested', id, JSON_OBJECT('payoutId', id, 'bankCode', bank_code) FROM payouts WHERE status = 'PENDING';
		COMMIT"
}

wait_until_done() {
	for _ in $(seq 400); do
		[ "$(sql "SELECT COUNT(*) FROM payouts WHERE status = 'PENDING'")" = 0 ] && return
		sleep 0.1
	done
	echo "payouts did not finish"; exit 1
}

lock_stats() { sql "SELECT GROUP_CONCAT(VARIABLE_VALUE ORDER BY VARIABLE_NAME SEPARATOR ' ') FROM performance_schema.global_status
	WHERE VARIABLE_NAME IN ('Innodb_row_lock_time', 'Innodb_row_lock_waits')"; }

compose up -d --wait >/dev/null 2>&1
case "$1" in
api)
	start_app PAYOUTS_WORKER_ENABLED=false
	add_accounts
	"${LOAD_JAVA:-$JAVA}" load-test/ApiLoad.java 32 10 999
	"${LOAD_JAVA:-$JAVA}" load-test/ApiLoad.java 32 10 1
	;;
workers)
	shift
	for setting in "$@"; do
		workers=${setting%%:*} latency=${setting##*:}
		start_app PAYOUTS_WORKERSPERBANK="$workers" BANK_SIMULATOR_LATENCY="$latency"
		add_accounts
		add_payouts "$WARM_UP" "warm-up-$setting-$RANDOM"
		wait_until_done
		read -r time_before waits_before <<<"$(lock_stats)"
		add_payouts "$PAYOUTS" "run-$setting-$RANDOM"
		start=$(now)
		wait_until_done
		end=$(now)
		read -r time_after waits_after <<<"$(lock_stats)"
		acquire=$(curl -s localhost:8080/actuator/metrics/hikaricp.connections.acquire | perl -ne 'print $1*1000 if /"MAX","value":([0-9.E-]+)/')
		perl -e 'printf "%s workers per bank, bank takes %s: %d payouts/s (%.1fs), %d row lock waits averaging %.1f ms, longest wait for a connection %.0f ms\n",
			$ARGV[0], $ARGV[1], $ARGV[2] / ($ARGV[4] - $ARGV[3]), $ARGV[4] - $ARGV[3], $ARGV[5], $ARGV[5] ? $ARGV[6] / $ARGV[5] : 0, $ARGV[7]' \
			"$workers" "$latency" "$PAYOUTS" "$start" "$end" $((waits_after - waits_before)) $((time_after - time_before)) "${acquire:-0}"
		stop_app
	done
	sql "SELECT CONCAT('check: ledger total ', (SELECT SUM(amount_kobo) FROM ledger_entries), ', still held ', (SELECT SUM(held_kobo) FROM accounts),
		', paid more than once ', (SELECT COUNT(*) FROM (SELECT 1 FROM transfers GROUP BY idempotency_key HAVING COUNT(*) > 1) d))"
	;;
esac

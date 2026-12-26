package dev.payout.engine.payout;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/** Sets money aside for payouts. Call it inside a transaction. */
@Component
class AccountHolds {

	private final JdbcClient jdbc;

	AccountHolds(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/** Locks the account and returns what it can spend. */
	long lockAndGetAvailable(long accountId) {
		if (accountId == PayoutService.SETTLEMENT_ACCOUNT_ID) {
			throw new AccountNotFoundException(accountId);
		}
		return jdbc.sql("SELECT balance_kobo - held_kobo FROM accounts WHERE id = ? FOR UPDATE")
			.param(accountId)
			.query(Long.class)
			.optional()
			.orElseThrow(() -> new AccountNotFoundException(accountId));
	}

	void hold(long accountId, long amountKobo) {
		change(accountId, amountKobo);
	}

	void release(long accountId, long amountKobo) {
		change(accountId, -amountKobo);
	}

	private void change(long accountId, long amountKobo) {
		jdbc.sql("UPDATE accounts SET held_kobo = held_kobo + ? WHERE id = ?").params(amountKobo, accountId).update();
	}

}

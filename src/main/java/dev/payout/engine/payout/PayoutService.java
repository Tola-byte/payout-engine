package dev.payout.engine.payout;

import java.util.Optional;

import dev.payout.engine.ledger.InsufficientFundsException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PayoutService {

	private final JdbcClient jdbc;

	public PayoutService(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Holds the money and records a PENDING payout. It never calls the bank, so the
	 * account is only locked for a moment.
	 */
	@Transactional
	public Payout request(PayoutCommand command) {
		// 1. Lock the account and read what it can spend.
		long available = jdbc.sql("SELECT balance_kobo - held_kobo FROM accounts WHERE id = ? FOR UPDATE")
			.param(command.accountId())
			.query(Long.class)
			.optional()
			.orElseThrow(() -> new AccountNotFoundException(command.accountId()));

		// 2. A retry gets the original payout back.
		Optional<Payout> existing = findByKey(command.idempotencyKey());
		if (existing.isPresent()) {
			if (!existing.get().matches(command)) {
				throw new IdempotencyKeyReusedException();
			}
			return existing.get();
		}

		// 3. Check the available balance.
		if (available < command.amountKobo()) {
			throw new InsufficientFundsException(command.accountId());
		}

		// 4. Hold the money and record the payout together.
		jdbc.sql("UPDATE accounts SET held_kobo = held_kobo + ? WHERE id = ?")
			.params(command.amountKobo(), command.accountId())
			.update();
		jdbc.sql("""
				INSERT INTO payouts (idempotency_key, account_id, amount_kobo, bank_code, bank_account_number, status)
				VALUES (?, ?, ?, ?, ?, 'PENDING')
				""")
			.params(command.idempotencyKey(), command.accountId(), command.amountKobo(), command.bankCode(),
					command.bankAccountNumber())
			.update();
		return findByKey(command.idempotencyKey()).orElseThrow();
	}

	public Optional<Payout> find(long id) {
		return jdbc.sql("SELECT * FROM payouts WHERE id = ?").param(id).query(Payout.class).optional();
	}

	private Optional<Payout> findByKey(String key) {
		return jdbc.sql("SELECT * FROM payouts WHERE idempotency_key = ?").param(key).query(Payout.class).optional();
	}

}

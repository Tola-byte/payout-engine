package dev.payout.engine.payout;

import java.util.Optional;

import dev.payout.engine.ledger.InsufficientFundsException;
import dev.payout.engine.ledger.TransferCommand;
import dev.payout.engine.ledger.TransferService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PayoutService {

	/** Our own account, created in V3__bank_settlement_account.sql. */
	static final long SETTLEMENT_ACCOUNT_ID = 1000;

	static final String PAYOUT_REQUESTED = "payout-requested";

	private final JdbcClient jdbc;

	private final TransferService transfers;

	public PayoutService(JdbcClient jdbc, TransferService transfers) {
		this.jdbc = jdbc;
		this.transfers = transfers;
	}

	/**
	 * Holds the money, records a PENDING payout and queues a message for the workers. It
	 * never calls the bank or Kafka, so the account is only locked for a moment.
	 */
	@Transactional
	public Payout request(PayoutCommand command) {
		if (command.accountId() == SETTLEMENT_ACCOUNT_ID) {
			throw new AccountNotFoundException(command.accountId());
		}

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

		// 4. Hold the money, record the payout and queue its message, all in this transaction.
		// Workers normally hear about it from Kafka; the requery job picks it up after a minute if not.
		jdbc.sql("UPDATE accounts SET held_kobo = held_kobo + ? WHERE id = ?")
			.params(command.amountKobo(), command.accountId())
			.update();
		jdbc.sql("""
				INSERT INTO payouts (idempotency_key, account_id, amount_kobo, bank_code, bank_account_number, status,
					next_attempt_at)
				VALUES (?, ?, ?, ?, ?, 'PENDING', NOW(6) + INTERVAL 1 MINUTE)
				""")
			.params(command.idempotencyKey(), command.accountId(), command.amountKobo(), command.bankCode(),
					command.bankAccountNumber())
			.update();
		Payout payout = findByKey(command.idempotencyKey()).orElseThrow();
		jdbc.sql("INSERT INTO outbox (topic, message_key, payload) VALUES (?, ?, ?)")
			.params(PAYOUT_REQUESTED, payout.bankCode(), String.valueOf(payout.id()))
			.update();
		return payout;
	}

	/** The bank paid: release the hold and take the money. Safe to call more than once. */
	@Transactional
	public void markSucceeded(long payoutId) {
		Payout payout = lockPayout(payoutId);
		if (!needsSettling(payout, PayoutStatus.SUCCEEDED)) {
			return;
		}
		// Lock both accounts lowest id first, as TransferService does, before changing either.
		jdbc.sql("SELECT id FROM accounts WHERE id IN (?, ?) ORDER BY id FOR UPDATE")
			.params(payout.accountId(), SETTLEMENT_ACCOUNT_ID)
			.query(Long.class)
			.list();
		releaseHold(payout);
		transfers.transfer(new TransferCommand("payout-" + payoutId, payout.accountId(), SETTLEMENT_ACCOUNT_ID,
				payout.amountKobo()));
		setStatus(payoutId, PayoutStatus.SUCCEEDED);
	}

	/** The bank definitely did not pay: release the hold. Never call this for a timeout. */
	@Transactional
	public void markFailed(long payoutId) {
		Payout payout = lockPayout(payoutId);
		if (!needsSettling(payout, PayoutStatus.FAILED)) {
			return;
		}
		releaseHold(payout);
		setStatus(payoutId, PayoutStatus.FAILED);
	}

	private Payout lockPayout(long id) {
		return jdbc.sql("SELECT * FROM payouts WHERE id = ? FOR UPDATE").param(id).query(Payout.class).single();
	}

	private static boolean needsSettling(Payout payout, PayoutStatus outcome) {
		if (payout.status() == PayoutStatus.PENDING) {
			return true;
		}
		if (payout.status() == outcome) {
			return false;
		}
		throw new IllegalStateException(
				"Payout %d is already %s, but was reported %s".formatted(payout.id(), payout.status(), outcome));
	}

	private void releaseHold(Payout payout) {
		jdbc.sql("UPDATE accounts SET held_kobo = held_kobo - ? WHERE id = ?")
			.params(payout.amountKobo(), payout.accountId())
			.update();
	}

	private void setStatus(long payoutId, PayoutStatus status) {
		jdbc.sql("UPDATE payouts SET status = ? WHERE id = ?").params(status.name(), payoutId).update();
	}

	public Optional<Payout> find(long id) {
		return jdbc.sql("SELECT * FROM payouts WHERE id = ?").param(id).query(Payout.class).optional();
	}

	private Optional<Payout> findByKey(String key) {
		return jdbc.sql("SELECT * FROM payouts WHERE idempotency_key = ?").param(key).query(Payout.class).optional();
	}

}

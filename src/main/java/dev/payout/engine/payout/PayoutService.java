package dev.payout.engine.payout;

import java.util.Optional;

import dev.payout.engine.ledger.InsufficientFundsException;
import dev.payout.engine.ledger.TransferCommand;
import dev.payout.engine.ledger.TransferService;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
public class PayoutService {

	/** Our own account, created in V3__bank_settlement_account.sql. */
	static final long SETTLEMENT_ACCOUNT_ID = 1000;

	static final String PAYOUT_REQUESTED = "payout-requested";

	private final JdbcClient jdbc;

	private final AccountHolds holds;

	private final TransferService transfers;

	private final JsonMapper json;

	public PayoutService(JdbcClient jdbc, AccountHolds holds, TransferService transfers, JsonMapper json) {
		this.jdbc = jdbc;
		this.holds = holds;
		this.transfers = transfers;
		this.json = json;
	}

	/**
	 * Holds the money, records a PENDING payout and queues a message for the workers. It
	 * never calls the bank or Kafka, so the account is only locked for a moment.
	 */
	@Transactional
	public Payout request(PayoutCommand command) {
		// 1. Lock the account and read what it can spend.
		long available = holds.lockAndGetAvailable(command.accountId());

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
		holds.hold(command.accountId(), command.amountKobo());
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
			.params(PAYOUT_REQUESTED, String.valueOf(payout.id()),
					json.writeValueAsString(new PayoutRequested(payout.id(), payout.bankCode())))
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
		holds.release(payout.accountId(), payout.amountKobo());
		transfers.transfer(new TransferCommand("payout-" + payoutId, payout.accountId(), SETTLEMENT_ACCOUNT_ID,
				payout.amountKobo()));
		jdbc.sql("UPDATE payouts SET status = 'SUCCEEDED' WHERE id = ?").param(payoutId).update();
	}

	/** The bank definitely did not pay: release the hold. Never call this for a timeout. */
	@Transactional
	public void markFailed(long payoutId) {
		Payout payout = lockPayout(payoutId);
		if (!needsSettling(payout, PayoutStatus.FAILED)) {
			return;
		}
		holds.release(payout.accountId(), payout.amountKobo());
		jdbc.sql("UPDATE payouts SET status = 'FAILED', failure_reason = 'DECLINED_BY_BANK' WHERE id = ?")
			.param(payoutId)
			.update();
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

	public Optional<Payout> find(long id) {
		return jdbc.sql("SELECT * FROM payouts WHERE id = ?").param(id).query(Payout.class).optional();
	}

	private Optional<Payout> findByKey(String key) {
		return jdbc.sql("SELECT * FROM payouts WHERE idempotency_key = ?").param(key).query(Payout.class).optional();
	}

}

package dev.payout.engine.ledger;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TransferService {

	private final JdbcClient jdbc;

	public TransferService(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	/**
	 * Moves money between two accounts and returns the transfer id. Calling it again
	 * with the same idempotency key returns the original id without moving money again.
	 */
	@Transactional
	public long transfer(TransferCommand command) {
		// 1. Lock both accounts, lowest id first (SELECT ... FOR UPDATE).
		long lowerId = Math.min(command.fromAccountId(), command.toAccountId());
		long higherId = Math.max(command.fromAccountId(), command.toAccountId());
		long lowerAvailable = lockAccount(lowerId);
		long higherAvailable = lockAccount(higherId);

		// 2. If this idempotency key already has a transfer, return its id.
		Optional<Long> existingId = jdbc.sql("SELECT id FROM transfers WHERE idempotency_key = ?")
			.param(command.idempotencyKey())
			.query(Long.class)
			.optional();
		if (existingId.isPresent()) {
			return existingId.get();
		}

		// 3. Check the sender's available balance; throw InsufficientFundsException if it's too low.
		long senderAvailable = command.fromAccountId() == lowerId ? lowerAvailable : higherAvailable;
		if (senderAvailable < command.amountKobo()) {
			throw new InsufficientFundsException(command.fromAccountId());
		}

		// 4. Insert the transfer and its two ledger entries.
		var keyHolder = new GeneratedKeyHolder();
		jdbc.sql("""
				INSERT INTO transfers (idempotency_key, from_account_id, to_account_id, amount_kobo)
				VALUES (?, ?, ?, ?)
				""")
			.params(command.idempotencyKey(), command.fromAccountId(), command.toAccountId(), command.amountKobo())
			.update(keyHolder);
		long transferId = keyHolder.getKey().longValue();
		insertEntry(transferId, command.fromAccountId(), -command.amountKobo());
		insertEntry(transferId, command.toAccountId(), command.amountKobo());

		// 5. Update both balances.
		addToBalance(command.fromAccountId(), -command.amountKobo());
		addToBalance(command.toAccountId(), command.amountKobo());

		return transferId;
	}

	private void insertEntry(long transferId, long accountId, long amountKobo) {
		jdbc.sql("INSERT INTO ledger_entries (transfer_id, account_id, amount_kobo) VALUES (?, ?, ?)")
			.params(transferId, accountId, amountKobo)
			.update();
	}

	private void addToBalance(long accountId, long amountKobo) {
		jdbc.sql("UPDATE accounts SET balance_kobo = balance_kobo + ? WHERE id = ?")
			.params(amountKobo, accountId)
			.update();
	}

	/** Locks the account and returns what it can spend: its balance minus money held for payouts. */
	private long lockAccount(long id) {
		return jdbc.sql("SELECT balance_kobo - held_kobo FROM accounts WHERE id = ? FOR UPDATE")
			.param(id)
			.query(Long.class)
			.single();
	}

}

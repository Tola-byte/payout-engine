package dev.payout.engine.payout;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class BatchService {

	private final JdbcClient jdbc;

	private final JdbcTemplate jdbcTemplate;

	private final AccountHolds holds;

	public BatchService(JdbcClient jdbc, JdbcTemplate jdbcTemplate, AccountHolds holds) {
		this.jdbc = jdbc;
		this.jdbcTemplate = jdbcTemplate;
		this.holds = holds;
	}

	private record Existing(long id, long accountId, String itemsHash) {
	}

	/**
	 * Goes through the items in order and accepts each one the remaining money covers. The
	 * others are recorded as FAILED with INSUFFICIENT_FUNDS. It all happens in one
	 * transaction, so a crash can't leave half a batch behind.
	 */
	@Transactional
	public Batch submit(BatchCommand command) {
		long remaining = holds.lockAndGetAvailable(command.accountId());
		String hash = hash(command.items());

		Optional<Existing> existing = jdbc.sql("SELECT id, account_id, items_hash FROM batches WHERE idempotency_key = ?")
			.param(command.idempotencyKey())
			.query(Existing.class)
			.optional();
		if (existing.isPresent()) {
			Existing batch = existing.get();
			if (batch.accountId() != command.accountId() || !batch.itemsHash().equals(hash)) {
				throw new IdempotencyKeyReusedException();
			}
			return find(batch.id()).orElseThrow();
		}

		jdbc.sql("INSERT INTO batches (idempotency_key, account_id, items_hash) VALUES (?, ?, ?)")
			.params(command.idempotencyKey(), command.accountId(), hash)
			.update();
		long batchId = jdbc.sql("SELECT id FROM batches WHERE idempotency_key = ?")
			.param(command.idempotencyKey())
			.query(Long.class)
			.single();

		long held = 0;
		List<Object[]> rows = new ArrayList<>();
		for (int i = 0; i < command.items().size(); i++) {
			var item = command.items().get(i);
			boolean covered = item.amountKobo() <= remaining;
			if (covered) {
				remaining -= item.amountKobo();
				held += item.amountKobo();
			}
			rows.add(new Object[] { "batch:" + batchId + ":" + i, batchId, command.accountId(), item.amountKobo(),
					item.bankCode(), item.bankAccountNumber(), covered ? "PENDING" : "FAILED",
					covered ? null : "INSUFFICIENT_FUNDS" });
		}
		holds.hold(command.accountId(), held);
		jdbcTemplate.batchUpdate("""
				INSERT INTO payouts (idempotency_key, batch_id, account_id, amount_kobo, bank_code, bank_account_number,
					status, failure_reason, next_attempt_at)
				VALUES (?, ?, ?, ?, ?, ?, ?, ?, NOW(6) + INTERVAL 1 MINUTE)
				""", rows);
		jdbc.sql("""
				INSERT INTO outbox (topic, message_key, payload)
				SELECT ?, id, JSON_OBJECT('payoutId', id, 'bankCode', bank_code) FROM payouts WHERE batch_id = ? AND status = 'PENDING' ORDER BY id
				""").params(PayoutService.PAYOUT_REQUESTED, batchId).update();
		return find(batchId).orElseThrow();
	}

	public Optional<Batch> find(long id) {
		return jdbc.sql("""
				SELECT b.id, b.account_id, COUNT(*) AS total, SUM(p.status = 'PENDING') AS pending,
					SUM(p.status = 'SUCCEEDED') AS succeeded, SUM(p.status = 'FAILED') AS failed
				FROM batches b JOIN payouts p ON p.batch_id = b.id
				WHERE b.id = ?
				GROUP BY b.id, b.account_id
				""").param(id).query(Batch.class).optional();
	}

	public List<Payout> findPayouts(long batchId) {
		return jdbc.sql("SELECT * FROM payouts WHERE batch_id = ? ORDER BY id")
			.param(batchId)
			.query(Payout.class)
			.list();
	}

	private static String hash(List<BatchCommand.Item> items) {
		try {
			var digest = MessageDigest.getInstance("SHA-256");
			for (var item : items) {
				digest.update("%d,%s,%s\n".formatted(item.amountKobo(), item.bankCode(), item.bankAccountNumber())
					.getBytes(StandardCharsets.UTF_8));
			}
			return HexFormat.of().formatHex(digest.digest());
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

}

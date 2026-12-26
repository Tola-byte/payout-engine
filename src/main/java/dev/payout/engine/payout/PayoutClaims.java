package dev.payout.engine.payout;

import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Hands out pending payouts for an attempt, each to one worker at a time. */
@Component
public class PayoutClaims {

	private static final int[] DELAYS_IN_SECONDS = { 10, 30, 60, 300, 1800 };

	private final JdbcClient jdbc;

	public PayoutClaims(JdbcClient jdbc) {
		this.jdbc = jdbc;
	}

	public record Claim(Payout payout, boolean firstAttempt) {
	}

	/**
	 * Claims a payout if it is new or due. It counts the attempt and schedules the next one
	 * before the bank is called, so a crash mid-call still leads to a requery. A payout that
	 * another worker is claiming is skipped.
	 */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public Optional<Claim> claim(long payoutId) {
		Optional<Payout> due = jdbc.sql("""
				SELECT * FROM payouts
				WHERE id = ? AND status = 'PENDING' AND needs_review = FALSE
					AND (attempts = 0 OR next_attempt_at <= NOW(6))
				FOR UPDATE SKIP LOCKED
				""").param(payoutId).query(Payout.class).optional();
		return due.map(payout -> {
			int attempts = jdbc.sql("SELECT attempts FROM payouts WHERE id = ?")
				.param(payoutId)
				.query(Integer.class)
				.single();
			int delay = DELAYS_IN_SECONDS[Math.min(attempts, DELAYS_IN_SECONDS.length - 1)];
			jdbc.sql("UPDATE payouts SET attempts = attempts + 1, next_attempt_at = NOW(6) + INTERVAL ? SECOND WHERE id = ?")
				.params(delay, payoutId)
				.update();
			return new Claim(payout, attempts == 0);
		});
	}

	/** Payouts whose next attempt is due, at most 100 per bank so a slow bank can't crowd out the rest. */
	public List<Payout> findDue() {
		return jdbc.sql("""
				SELECT * FROM (
					SELECT p.*, ROW_NUMBER() OVER (PARTITION BY bank_code ORDER BY next_attempt_at) AS place
					FROM payouts p
					WHERE status = 'PENDING' AND needs_review = FALSE AND next_attempt_at <= NOW(6)
				) due
				WHERE place <= 100
				""").query(Payout.class).list();
	}

	/** Stops automatic attempts on a payout that is still unclear after 24 hours. Returns true if it did. */
	public boolean flagForReviewIfOverdue(long payoutId) {
		return jdbc.sql("""
				UPDATE payouts SET needs_review = TRUE
				WHERE id = ? AND status = 'PENDING' AND created_at < NOW(6) - INTERVAL 24 HOUR
				""").param(payoutId).update() == 1;
	}

}

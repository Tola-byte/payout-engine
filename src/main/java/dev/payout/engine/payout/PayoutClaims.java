package dev.payout.engine.payout;

import java.util.Optional;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Hands out pending payouts that are due for an attempt, each to one worker at a time. */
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
	 * Counts the attempt and schedules the next one before the bank is called, so a crash
	 * mid-call still leads to a requery. SKIP LOCKED makes workers pass over each other's
	 * rows. READ COMMITTED avoids gap locks, which could deadlock workers here.
	 */
	@Transactional(isolation = Isolation.READ_COMMITTED)
	public Optional<Claim> claimNext() {
		Optional<Payout> due = jdbc.sql("""
				SELECT * FROM payouts
				WHERE status = 'PENDING' AND needs_review = FALSE AND next_attempt_at <= NOW(6)
				ORDER BY next_attempt_at LIMIT 1
				FOR UPDATE SKIP LOCKED
				""").query(Payout.class).optional();
		return due.map(payout -> {
			int attempts = jdbc.sql("SELECT attempts FROM payouts WHERE id = ?")
				.param(payout.id())
				.query(Integer.class)
				.single();
			int delay = DELAYS_IN_SECONDS[Math.min(attempts, DELAYS_IN_SECONDS.length - 1)];
			jdbc.sql("UPDATE payouts SET attempts = attempts + 1, next_attempt_at = NOW(6) + INTERVAL ? SECOND WHERE id = ?")
				.params(delay, payout.id())
				.update();
			return new Claim(payout, attempts == 0);
		});
	}

	/** Stops automatic attempts on a payout that is still unclear after 24 hours. Returns true if it did. */
	public boolean flagForReviewIfOverdue(long payoutId) {
		return jdbc.sql("""
				UPDATE payouts SET needs_review = TRUE
				WHERE id = ? AND status = 'PENDING' AND created_at < NOW(6) - INTERVAL 24 HOUR
				""").param(payoutId).update() == 1;
	}

}

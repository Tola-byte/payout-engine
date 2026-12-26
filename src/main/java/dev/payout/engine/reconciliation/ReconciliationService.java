package dev.payout.engine.reconciliation;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import dev.payout.engine.bank.BankRouter;
import dev.payout.engine.bank.SettledTransfer;
import dev.payout.engine.payout.PayoutService;
import dev.payout.engine.payout.PayoutStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

/**
 * Compares our payouts with what each provider says it paid. It fixes a payout only when
 * the answer is certain, and records everything else for a person.
 */
@Service
public class ReconciliationService {

	private static final Logger log = LoggerFactory.getLogger(ReconciliationService.class);

	private static final Duration WINDOW = Duration.ofHours(48);

	private static final int CHUNK = 1000;

	private final JdbcClient jdbc;

	private final PayoutService payouts;

	private final BankRouter bank;

	public ReconciliationService(JdbcClient jdbc, PayoutService payouts, BankRouter bank) {
		this.jdbc = jdbc;
		this.payouts = payouts;
		this.bank = bank;
	}

	public record Issue(long id, String provider, String reference, IssueType type) {
	}

	private record OurPayout(String reference, long id, long amountKobo, PayoutStatus status, String provider) {
	}

	/** One unreachable provider doesn't stop the others from being checked. */
	public void reconcile() {
		for (String provider : bank.providerNames()) {
			try {
				reconcile(provider);
			}
			catch (RuntimeException ex) {
				log.error("Could not reconcile {}", provider, ex);
			}
		}
	}

	private void reconcile(String provider) {
		// Read our paid list before asking for the report. A payout that succeeds in between is
		// then only in the report, instead of looking like it is missing from it. Starting an
		// hour later than the report leaves room for clocks that disagree.
		List<String> weSayPaid = jdbc.sql("""
				SELECT CONCAT('payout-', id) FROM payouts
				WHERE provider = ? AND status = 'SUCCEEDED' AND created_at >= NOW(6) - INTERVAL 47 HOUR
				""").param(provider).query(String.class).list();
		List<SettledTransfer> report = bank.settledSince(provider, Instant.now().minus(WINDOW));

		for (int from = 0; from < report.size(); from += CHUNK) {
			var lines = report.subList(from, Math.min(from + CHUNK, report.size()));
			Map<String, OurPayout> ours = findOurs(lines);
			for (var line : lines) {
				check(provider, line, ours.get(line.reference()));
			}
		}

		Set<String> reported = report.stream().map(SettledTransfer::reference).collect(Collectors.toSet());
		for (String reference : weSayPaid) {
			if (!reported.contains(reference)) {
				flag(provider, reference, IssueType.MISSING_FROM_REPORT);
			}
		}
	}

	private void check(String provider, SettledTransfer line, OurPayout ours) {
		if (ours == null) {
			flag(provider, line.reference(), IssueType.UNKNOWN_REFERENCE);
		}
		else if (!provider.equals(ours.provider())) {
			flag(provider, line.reference(), IssueType.PAID_BY_WRONG_PROVIDER);
		}
		else if (ours.amountKobo() != line.amountKobo()) {
			flag(provider, line.reference(), IssueType.AMOUNT_DIFFERS);
		}
		else if (ours.status() == PayoutStatus.FAILED) {
			flag(provider, line.reference(), IssueType.PAID_BUT_WE_SAY_FAILED);
		}
		else if (ours.status() == PayoutStatus.PENDING) {
			try {
				payouts.markSucceeded(ours.id());
				log.info("Reconciliation settled {}, which {} had paid", line.reference(), provider);
			}
			catch (IllegalStateException ex) {
				// It was marked failed after we read it.
				flag(provider, line.reference(), IssueType.PAID_BUT_WE_SAY_FAILED);
			}
		}
	}

	private Map<String, OurPayout> findOurs(List<SettledTransfer> lines) {
		List<Long> ids = lines.stream()
			.map(SettledTransfer::reference)
			.filter(reference -> reference.matches("payout-[0-9]{1,18}"))
			.map(reference -> Long.valueOf(reference.substring("payout-".length())))
			.toList();
		Map<String, OurPayout> found = new HashMap<>();
		if (!ids.isEmpty()) {
			jdbc.sql("""
					SELECT CONCAT('payout-', id) AS reference, id, amount_kobo, status, provider
					FROM payouts WHERE id IN (:ids)
					""")
				.param("ids", ids)
				.query(OurPayout.class)
				.list()
				.forEach(payout -> found.put(payout.reference(), payout));
		}
		return found;
	}

	/** Records an issue once, however many times we see it. */
	private void flag(String provider, String reference, IssueType type) {
		try {
			jdbc.sql("INSERT INTO reconciliation_issues (provider, reference, type) VALUES (?, ?, ?)")
				.params(provider, reference, type.name())
				.update();
			log.error("Reconciliation issue: {} for {} at {}", type, reference, provider);
		}
		catch (DuplicateKeyException ex) {
			// already reported
		}
	}

	public List<Issue> findIssues() {
		return jdbc.sql("SELECT id, provider, reference, type FROM reconciliation_issues ORDER BY id")
			.query(Issue.class)
			.list();
	}

}

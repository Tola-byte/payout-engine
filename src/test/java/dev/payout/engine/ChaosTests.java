package dev.payout.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import dev.payout.engine.bank.BankClient;
import dev.payout.engine.bank.BankResult;
import dev.payout.engine.bank.BankRouter;
import dev.payout.engine.bank.BankSimulator;
import dev.payout.engine.bank.BankTransfer;
import dev.payout.engine.ledger.InsufficientFundsException;
import dev.payout.engine.ledger.TransferCommand;
import dev.payout.engine.ledger.TransferService;
import dev.payout.engine.payout.PayoutClaims;
import dev.payout.engine.payout.PayoutCommand;
import dev.payout.engine.payout.PayoutProcessor;
import dev.payout.engine.payout.PayoutService;
import dev.payout.engine.reconciliation.ReconciliationService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Breaks everything at once, at random: providers that stall, lose requests, decline and
 * return errors, workers that freeze or crash, and clients that send everything twice.
 * Whatever happens on the way, the money must be right at the end.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
@Timeout(90)
class ChaosTests {

	private static final int PAYOUTS = 200;

	private static final long ADA = 1;

	private static final long BOLA = 2;

	private static final long OPENING_BALANCE = 1_000_000;

	private static final Duration TIMEOUT = Duration.ofMillis(200);

	private static final Duration STALL = Duration.ofMillis(500);

	@Autowired
	PayoutService payouts;

	@Autowired
	PayoutClaims claims;

	@Autowired
	TransferService transfers;

	@Autowired
	JdbcClient jdbc;

	@Test
	void moneyIsRightAfterEverythingGoesWrong() throws Exception {
		for (var table : List.of("ledger_entries", "transfers", "payouts", "batches", "outbox",
				"reconciliation_issues")) {
			jdbc.sql("DELETE FROM " + table).update();
		}
		jdbc.sql("DELETE FROM accounts WHERE id <> 1000").update();
		jdbc.sql("UPDATE accounts SET balance_kobo = 0, held_kobo = 0 WHERE id = 1000").update();
		jdbc.sql("INSERT INTO accounts (id, name, balance_kobo) VALUES (1, 'Ada', ?), (2, 'Bola', 0)")
			.param(OPENING_BALANCE)
			.update();

		try (var providerA = new BankSimulator(0, STALL); var providerB = new BankSimulator(0, STALL)) {
			var router = new ChaoticRouter(List.of(new BankClient("provider-a", providerA.url(), TIMEOUT),
					new BankClient("provider-b", providerB.url(), TIMEOUT)));
			var processor = new PayoutProcessor(claims, payouts, router);

			List<Future<?>> tasks = new ArrayList<>();
			try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
				var clientsRunning = new AtomicInteger(2);
				for (int client = 0; client < 2; client++) {
					tasks.add(executor.submit(() -> {
						try {
							sendEverything();
						}
						finally {
							clientsRunning.decrementAndGet();
						}
					}));
				}
				for (int worker = 0; worker < 16; worker++) {
					tasks.add(executor.submit(() -> work(processor, clientsRunning)));
				}
			}
			for (var task : tasks) {
				task.get();
			}
			// Let requests that are still stalled reach the providers.
			Thread.sleep(STALL.plusMillis(500));

			assertThat(router.crashes.get()).as("crashes").isPositive();
			assertMoneyIsRight(providerA, providerB);

			var reconciliation = new ReconciliationService(jdbc, payouts, router);
			reconciliation.reconcile();
			assertThat(reconciliation.findIssues()).isEmpty();
		}
	}

	private void assertMoneyIsRight(BankSimulator... providers) {
		List<String> paidByProviders = new ArrayList<>();
		for (var provider : providers) {
			provider.settledSince(Instant.EPOCH).forEach(transfer -> paidByProviders.add(transfer.reference()));
		}
		List<String> paidByUs = jdbc.sql("SELECT CONCAT('payout-', id) FROM payouts WHERE status = 'SUCCEEDED'")
			.query(String.class)
			.list();

		assertThat(number("SELECT COUNT(*) FROM payouts WHERE status = 'PENDING'")).as("unfinished").isZero();
		assertThat(paidByProviders).as("paid once each, and only if we say so").containsExactlyInAnyOrderElementsOf(paidByUs);
		assertThat(paidByUs).hasSizeBetween(1, PAYOUTS - 1);

		long paidOut = number("SELECT SUM(amount_kobo) FROM payouts WHERE status = 'SUCCEEDED'");
		long bola = number("SELECT balance_kobo FROM accounts WHERE id = 2");
		assertThat(number("SELECT balance_kobo FROM accounts WHERE id = 1")).isEqualTo(OPENING_BALANCE - paidOut - bola);
		assertThat(number("SELECT balance_kobo FROM accounts WHERE id = 1000")).isEqualTo(paidOut);
		assertThat(number("SELECT SUM(held_kobo) FROM accounts")).as("money still held").isZero();
		assertThat(number("SELECT SUM(amount_kobo) FROM ledger_entries")).as("ledger total").isZero();
		assertThat(number("SELECT SUM(amount_kobo) FROM ledger_entries WHERE account_id = 1"))
			.isEqualTo(-paidOut - bola);
	}

	/** Both clients use the same keys, so every request is sent twice. */
	private void sendEverything() {
		for (int i = 0; i < PAYOUTS; i++) {
			int n = i;
			ignoringEmptyAccount(() -> payouts
				.request(new PayoutCommand("p-" + n, ADA, 1_000 + n, n % 2 == 0 ? "058" : "044", "0000000005")));
			ignoringEmptyAccount(() -> transfers.transfer(new TransferCommand("t-" + n, ADA, BOLA, 500)));
		}
	}

	private static void ignoringEmptyAccount(Runnable action) {
		try {
			action.run();
		}
		catch (InsufficientFundsException ex) {
			// expected now and then
		}
	}

	/** Keeps retrying random payouts without waiting, so workers often collide on the same one. */
	private void work(PayoutProcessor processor, AtomicInteger clientsRunning) {
		while (true) {
			boolean moreMayCome = clientsRunning.get() > 0;
			Optional<Long> id = jdbc.sql("SELECT id FROM payouts WHERE status = 'PENDING' ORDER BY RAND() LIMIT 1")
				.query(Long.class)
				.optional();
			if (id.isPresent()) {
				jdbc.sql("UPDATE payouts SET next_attempt_at = NOW(6) WHERE id = ?").param(id.get()).update();
				processor.process(id.get());
			}
			else if (!moreMayCome) {
				return;
			}
		}
	}

	private long number(String sql) {
		return jdbc.sql(sql).query(Long.class).single();
	}

	/** Adds the failures that happen on our side of the network. */
	private static class ChaoticRouter extends BankRouter {

		final AtomicInteger crashes = new AtomicInteger();

		ChaoticRouter(List<BankClient> providers) {
			super(providers, 5, Duration.ofMillis(100));
		}

		/** Prefers a random provider, then sometimes freezes before the worker can use it. */
		@Override
		public Optional<String> choose(String bankCode, Set<String> excluded) {
			Set<String> skipped = new HashSet<>(excluded);
			skipped.add(chance(50) ? "provider-a" : "provider-b");
			Optional<String> choice = super.choose(bankCode, skipped).or(() -> super.choose(bankCode, excluded));
			if (chance(30)) {
				sleep(ThreadLocalRandom.current().nextInt(400));
			}
			return choice;
		}

		@Override
		public BankResult send(String provider, BankTransfer transfer) {
			if (chance(10)) {
				return BankResult.NOT_SENT;
			}
			BankResult result = super.send(provider, transfer);
			if (chance(15)) {
				crashes.incrementAndGet();
				throw new IllegalStateException("Worker crashed before saving " + result);
			}
			return result;
		}

		private static boolean chance(int percent) {
			return ThreadLocalRandom.current().nextInt(100) < percent;
		}

		private static void sleep(long millis) {
			try {
				Thread.sleep(millis);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		}

	}

}

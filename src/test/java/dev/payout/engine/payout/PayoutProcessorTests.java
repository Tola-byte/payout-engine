package dev.payout.engine.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dev.payout.engine.TestcontainersConfiguration;
import dev.payout.engine.bank.BankClient;
import dev.payout.engine.bank.BankRouter;
import dev.payout.engine.bank.BankSimulator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@Timeout(60)
class PayoutProcessorTests {

	private static final long ADA = 1;

	private static final String PAYS = "0123456789";

	private static final String DECLINES = "0000000001";

	private static final String PAYS_BUT_ANSWERS_LATE = "0000000002";

	private static final String FIRST_REQUEST_GETS_STUCK = "0000000003";

	@Autowired
	PayoutService payouts;

	@Autowired
	PayoutClaims claims;

	@Autowired
	JdbcClient jdbc;

	/** Provider A, which is always preferred. */
	BankSimulator bank;

	BankSimulator providerB;

	PayoutProcessor processor;

	@BeforeEach
	void setUp() throws Exception {
		for (var table : List.of("ledger_entries", "transfers", "payouts", "batches", "outbox")) {
			jdbc.sql("DELETE FROM " + table).update();
		}
		jdbc.sql("DELETE FROM accounts WHERE id <> 1000").update();
		jdbc.sql("UPDATE accounts SET balance_kobo = 0, held_kobo = 0 WHERE id = 1000").update();
		jdbc.sql("INSERT INTO accounts (id, name, balance_kobo) VALUES (1, 'Ada', 10000)").update();
		bank = new BankSimulator(0, Duration.ofMillis(1500));
		providerB = new BankSimulator(0, Duration.ofMillis(1500));
		var timeout = Duration.ofMillis(500);
		var router = new BankRouter(List.of(new BankClient("provider-a", bank.url(), timeout),
				new BankClient("provider-b", providerB.url(), timeout)), 2, Duration.ofMinutes(1));
		processor = new PayoutProcessor(claims, payouts, router);
	}

	@AfterEach
	void stopBanks() {
		bank.close();
		providerB.close();
	}

	@Test
	void paidPayoutIsSettled() {
		long id = request("p-1", 4_000, PAYS);

		assertThat(processor.process(id)).isTrue();

		assertPayout(id, PayoutStatus.SUCCEEDED, 6_000, 0);
		assertThat(processor.process(id)).isFalse();
	}

	@Test
	void declinedPayoutReleasesTheMoney() {
		long id = request("p-1", 4_000, DECLINES);

		processor.process(id);

		assertPayout(id, PayoutStatus.FAILED, 10_000, 0);
	}

	@Test
	void timeoutKeepsTheMoneyHeldUntilARequeryFindsThePayment() {
		long id = request("p-1", 4_000, PAYS_BUT_ANSWERS_LATE);

		processor.process(id);
		assertPayout(id, PayoutStatus.PENDING, 10_000, 4_000);
		assertThat(processor.process(id)).as("waits before trying again").isFalse();

		makeDue();
		processor.process(id);

		assertPayout(id, PayoutStatus.SUCCEEDED, 6_000, 0);
		assertThat(bank.requestsHandled()).isEqualTo(1);
		assertThat(providerB.requestsHandled()).as("never switches provider after a timeout").isZero();
	}

	@Test
	void resendingAStuckRequestPaysOnce() {
		long id = request("p-1", 4_000, FIRST_REQUEST_GETS_STUCK);

		processor.process(id);
		assertPayout(id, PayoutStatus.PENDING, 10_000, 4_000);
		makeDue();
		processor.process(id);

		assertPayout(id, PayoutStatus.SUCCEEDED, 6_000, 0);
		await().atMost(Duration.ofSeconds(10)).until(() -> bank.requestsHandled() == 2);
		assertThat(bank.paymentCount()).isEqualTo(1);
		assertThat(providerB.requestsHandled()).isZero();
	}

	@Test
	void unclearPayoutIsFlaggedAfterADayAndKeepsItsHold() {
		long id = request("p-1", 4_000, PAYS_BUT_ANSWERS_LATE);

		processor.process(id);
		assertThat(needsReview(id)).isFalse();
		bank.close();

		jdbc.sql("UPDATE payouts SET created_at = NOW(6) - INTERVAL 25 HOUR").update();
		makeDue();
		processor.process(id);

		assertThat(needsReview(id)).isTrue();
		assertPayout(id, PayoutStatus.PENDING, 10_000, 4_000);
		makeDue();
		assertThat(processor.process(id)).isFalse();
	}

	@Test
	void manyWorkersSendEachPayoutOnce() throws Exception {
		List<Long> ids = new ArrayList<>();
		for (int i = 0; i < 40; i++) {
			ids.add(request("p-" + i, 100, PAYS));
		}

		List<Future<?>> workers = new ArrayList<>();
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			for (int i = 0; i < 8; i++) {
				workers.add(executor.submit(() -> ids.forEach(processor::process)));
			}
		}
		for (var worker : workers) {
			worker.get();
		}

		assertThat(bank.requestsHandled()).isEqualTo(40);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM payouts WHERE status = 'SUCCEEDED' AND attempts = 1")
			.query(Long.class)
			.single()).isEqualTo(40);
		assertThat(column("balance_kobo")).isEqualTo(6_000);
		assertThat(column("held_kobo")).isZero();
	}

	@Test
	void slowBankDoesNotHoldUpAnotherBank() throws Exception {
		try (var lanes = new BankLanes(processor, 5)) {
			for (int i = 0; i < 30; i++) {
				lanes.submit("058", request("slow-" + i, 100, PAYS_BUT_ANSWERS_LATE));
			}
			long other = payouts.request(new PayoutCommand("other", ADA, 100, "044", PAYS)).id();
			lanes.submit("044", other);

			await().atMost(Duration.ofSeconds(10))
				.until(() -> payouts.find(other).orElseThrow().status() == PayoutStatus.SUCCEEDED);

			assertThat(jdbc.sql("SELECT COUNT(*) FROM payouts WHERE bank_code = '058' AND attempts = 0")
				.query(Long.class)
				.single()).as("payouts still waiting for the slow bank").isPositive();
		}
	}

	@Test
	void unreachableProviderIsReplacedStraightAway() {
		long id = request("p-1", 4_000, PAYS);
		bank.close();

		processor.process(id);

		assertPayout(id, PayoutStatus.SUCCEEDED, 6_000, 0);
		assertThat(provider(id)).isEqualTo("provider-b");
	}

	@Test
	void payoutStaysHeldAndUnassignedWhenNoProviderIsReachable() {
		long id = request("p-1", 4_000, PAYS);
		bank.close();
		providerB.close();

		processor.process(id);

		assertPayout(id, PayoutStatus.PENDING, 10_000, 4_000);
		assertThat(provider(id)).isNull();
	}

	@Test
	void openCircuitSendsNewPayoutsForThatBankToTheOtherProvider() {
		processor.process(request("slow-1", 100, PAYS_BUT_ANSWERS_LATE));
		processor.process(request("slow-2", 100, PAYS_BUT_ANSWERS_LATE));

		long sameBank = request("same-bank", 100, PAYS);
		long otherBank = payouts.request(new PayoutCommand("other-bank", ADA, 100, "044", PAYS)).id();
		processor.process(sameBank);
		processor.process(otherBank);

		assertThat(provider(sameBank)).isEqualTo("provider-b");
		assertThat(provider(otherBank)).isEqualTo("provider-a");
	}

	@Test
	void workerThatFellBehindCannotPickAProvider() {
		long id = request("p-1", 4_000, PAYS);
		var stale = claims.claim(id).orElseThrow();
		makeDue();
		var current = claims.claim(id).orElseThrow();

		assertThat(claims.assignProvider(stale, "provider-b")).isFalse();
		assertThat(claims.assignProvider(current, "provider-a")).isTrue();
	}

	@Test
	void requeryJobFindsPayoutsOnlyOnceTheyAreDue() {
		long id = request("p-1", 4_000, PAYS);
		assertThat(claims.findDue()).isEmpty();

		makeDue();

		assertThat(claims.findDue()).extracting(Payout::id).containsExactly(id);
	}

	private long request(String key, long amountKobo, String accountNumber) {
		return payouts.request(new PayoutCommand(key, ADA, amountKobo, "058", accountNumber)).id();
	}

	/** Skips the wait before the next attempt. */
	private void makeDue() {
		jdbc.sql("UPDATE payouts SET next_attempt_at = NOW(6)").update();
	}

	private String provider(long id) {
		return jdbc.sql("SELECT provider FROM payouts WHERE id = ?")
			.param(id)
			.query((row, number) -> row.getString("provider"))
			.list()
			.getFirst();
	}

	private boolean needsReview(long id) {
		return jdbc.sql("SELECT needs_review FROM payouts WHERE id = ?").param(id).query(Boolean.class).single();
	}

	private void assertPayout(long id, PayoutStatus status, long balance, long held) {
		assertThat(payouts.find(id).orElseThrow().status()).isEqualTo(status);
		assertThat(column("balance_kobo")).isEqualTo(balance);
		assertThat(column("held_kobo")).isEqualTo(held);
	}

	private long column(String name) {
		return jdbc.sql("SELECT " + name + " FROM accounts WHERE id = ?").param(ADA).query(Long.class).single();
	}

}

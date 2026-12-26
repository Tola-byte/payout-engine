package dev.payout.engine.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import dev.payout.engine.TestcontainersConfiguration;
import dev.payout.engine.ledger.InsufficientFundsException;
import dev.payout.engine.ledger.TransferCommand;
import dev.payout.engine.ledger.TransferService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.web.servlet.assertj.MockMvcTester;
import org.springframework.test.web.servlet.assertj.MvcTestResult;
import org.springframework.web.context.WebApplicationContext;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@Timeout(60)
class PayoutTests {

	private static final long ADA = 1;

	private static final long BOLA = 2;

	@Autowired
	PayoutService payouts;

	@Autowired
	TransferService transfers;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	WebApplicationContext context;

	@BeforeEach
	void resetDatabase() {
		for (var table : List.of("ledger_entries", "transfers", "payouts", "batches", "outbox")) {
			jdbc.sql("DELETE FROM " + table).update();
		}
		jdbc.sql("DELETE FROM accounts WHERE id <> 1000").update();
		jdbc.sql("UPDATE accounts SET balance_kobo = 0, held_kobo = 0 WHERE id = 1000").update();
		createAccount(ADA, naira(10_000));
		createAccount(BOLA, 0);
	}

	@Test
	void holdsTheMoneyWithoutChangingTheTotalBalance() {
		var payout = payouts.request(payout("p-1", naira(4_000)));

		assertThat(payout.status()).isEqualTo(PayoutStatus.PENDING);
		assertThat(column("balance_kobo")).isEqualTo(naira(10_000));
		assertThat(column("held_kobo")).isEqualTo(naira(4_000));
	}

	@Test
	void heldMoneyCannotBeTransferredButTheRestCan() {
		payouts.request(payout("p-1", naira(4_000)));

		assertThatThrownBy(() -> transfers.transfer(new TransferCommand("t-1", ADA, BOLA, naira(6_001))))
			.isInstanceOf(InsufficientFundsException.class);
		transfers.transfer(new TransferCommand("t-2", ADA, BOLA, naira(6_000)));

		assertThat(column("balance_kobo")).isEqualTo(naira(4_000));
	}

	@Test
	void retryHoldsTheMoneyOnceEvenWhenNothingIsLeft() {
		var first = payouts.request(payout("p-1", naira(10_000)));
		var retry = payouts.request(payout("p-1", naira(10_000)));

		assertThat(retry).isEqualTo(first);
		assertThat(column("held_kobo")).isEqualTo(naira(10_000));
		assertThat(jdbc.sql("SELECT message_key FROM outbox").query(Long.class).list()).containsExactly(first.id());
	}

	@Test
	void competingPayoutsAndTransfersCannotOverspend() throws Exception {
		List<Callable<Object>> calls = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			var payout = payout("p-" + i, naira(8_000));
			var transfer = new TransferCommand("t-" + i, ADA, BOLA, naira(8_000));
			calls.add(() -> payouts.request(payout));
			calls.add(() -> transfers.transfer(transfer));
		}

		var failures = runTogether(calls);

		assertThat(failures).hasSize(19).allMatch(InsufficientFundsException.class::isInstance);
		assertThat(column("balance_kobo - held_kobo")).isEqualTo(naira(2_000));
	}

	@Test
	void successTakesTheMoneyAndKeepsTheLedgerBalanced() {
		var payout = payouts.request(payout("p-1", naira(4_000)));

		payouts.markSucceeded(payout.id());

		assertThat(payouts.find(payout.id()).orElseThrow().status()).isEqualTo(PayoutStatus.SUCCEEDED);
		assertThat(column("balance_kobo")).isEqualTo(naira(6_000));
		assertThat(column("held_kobo")).isZero();
		assertThat(jdbc.sql("SELECT balance_kobo FROM accounts WHERE id = 1000").query(Long.class).single())
			.isEqualTo(naira(4_000));
		assertThat(jdbc.sql("SELECT SUM(amount_kobo) FROM ledger_entries").query(Long.class).single()).isZero();
	}

	@Test
	void failureOnlyReleasesThatPayoutsHold() {
		var failing = payouts.request(payout("p-1", naira(4_000)));
		payouts.request(payout("p-2", naira(1_000)));

		payouts.markFailed(failing.id());
		payouts.markFailed(failing.id());

		assertThat(column("balance_kobo")).isEqualTo(naira(10_000));
		assertThat(column("held_kobo")).isEqualTo(naira(1_000));
	}

	@Test
	void successReportedManyTimesAtOnceDebitsOnce() throws Exception {
		var payout = payouts.request(payout("p-1", naira(4_000)));
		Callable<Object> paid = () -> {
			payouts.markSucceeded(payout.id());
			return null;
		};

		assertThat(runTogether(Collections.nCopies(10, paid))).isEmpty();

		assertThat(column("balance_kobo")).isEqualTo(naira(6_000));
		assertThat(column("held_kobo")).isZero();
	}

	@Test
	void conflictingOutcomeIsRejected() {
		var payout = payouts.request(payout("p-1", naira(4_000)));
		payouts.markFailed(payout.id());

		assertThatThrownBy(() -> payouts.markSucceeded(payout.id())).isInstanceOf(IllegalStateException.class);

		assertThat(column("balance_kobo")).isEqualTo(naira(10_000));
	}

	@Test
	void apiAcceptsAPayoutAndReturnsItLater() {
		var created = post("p-1", body(naira(4_000)));
		assertThat(created).hasStatus(202).bodyJson().extractingPath("$.status").isEqualTo("PENDING");

		long id = jdbc.sql("SELECT id FROM payouts").query(Long.class).single();
		assertThat(mvc().get().uri("/payouts/{id}", id)).hasStatusOk()
			.bodyJson()
			.extractingPath("$.bankAccountNumber")
			.isEqualTo("0123456789");
		assertThat(mvc().get().uri("/payouts/{id}", id + 1)).hasStatus(404);
	}

	@Test
	void apiExplainsWhyItRejectsAPayout() {
		post("used", body(naira(1_000)));

		assertThat(post("used", body(naira(2_000)))).hasStatus(409);
		assertThat(post("too-much", body(naira(50_000)))).hasStatus(422);
		assertThat(post("no-account", body(naira(1_000)).replace("\"accountId\": 1", "\"accountId\": 99"))).hasStatus(404);
		assertThat(post("negative", body(-1))).hasStatus(400);
		assertThat(post("k".repeat(101), body(naira(1_000)))).hasStatus(400);
		assertThat(mvc().post().uri("/payouts").contentType(MediaType.APPLICATION_JSON).content(body(100)))
			.hasStatus(400);
		assertThat(column("held_kobo")).isEqualTo(naira(1_000));
	}

	private MockMvcTester mvc() {
		return MockMvcTester.from(context);
	}

	private MvcTestResult post(String key, String body) {
		return mvc().post()
			.uri("/payouts")
			.header("Idempotency-Key", key)
			.contentType(MediaType.APPLICATION_JSON)
			.content(body)
			.exchange();
	}

	private static String body(long amountKobo) {
		return """
				{"accountId": 1, "amountKobo": %d, "bankCode": "058", "bankAccountNumber": "0123456789"}
				""".formatted(amountKobo);
	}

	private static PayoutCommand payout(String key, long amountKobo) {
		return new PayoutCommand(key, ADA, amountKobo, "058", "0123456789");
	}

	/** Starts every call at the same moment and returns the failures. */
	private static List<Throwable> runTogether(List<Callable<Object>> calls) throws InterruptedException {
		var start = new CountDownLatch(1);
		var failures = new ArrayList<Throwable>();
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<Object>> futures = new ArrayList<>();
			for (var call : calls) {
				futures.add(executor.submit(() -> {
					start.await();
					return call.call();
				}));
			}
			start.countDown();
			for (var future : futures) {
				try {
					future.get();
				}
				catch (ExecutionException ex) {
					failures.add(ex.getCause());
				}
			}
		}
		return failures;
	}

	private static long naira(long amount) {
		return amount * 100;
	}

	private void createAccount(long id, long balanceKobo) {
		jdbc.sql("INSERT INTO accounts (id, name, balance_kobo) VALUES (?, ?, ?)")
			.params(id, "account-" + id, balanceKobo)
			.update();
	}

	private long column(String expression) {
		return jdbc.sql("SELECT " + expression + " FROM accounts WHERE id = ?").param(ADA).query(Long.class).single();
	}

}

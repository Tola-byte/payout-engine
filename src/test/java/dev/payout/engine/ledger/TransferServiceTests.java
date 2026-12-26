package dev.payout.engine.ledger;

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
class TransferServiceTests {

	private static final long ADA = 1;

	private static final long BOLA = 2;

	@Autowired
	TransferService transfers;

	@Autowired
	JdbcClient jdbc;

	@BeforeEach
	void resetDatabase() {
		jdbc.sql("DELETE FROM ledger_entries").update();
		jdbc.sql("DELETE FROM transfers").update();
		jdbc.sql("DELETE FROM payouts").update();
		jdbc.sql("DELETE FROM batches").update();
		jdbc.sql("DELETE FROM accounts WHERE id <> 1000").update();
	}

	@Test
	void movesMoneyAndWritesBalancedEntries() {
		createAccount(ADA, naira(10_000));
		createAccount(BOLA, 0);

		long id = transfers.transfer(new TransferCommand("t-1", ADA, BOLA, naira(4_000)));

		assertThat(balance(ADA)).isEqualTo(naira(6_000));
		assertThat(balance(BOLA)).isEqualTo(naira(4_000));
		assertThat(entry(id, ADA)).isEqualTo(-naira(4_000));
		assertThat(entry(id, BOLA)).isEqualTo(naira(4_000));
	}

	@Test
	void rejectsTransferWhenBalanceIsTooLow() {
		createAccount(ADA, naira(1_000));
		createAccount(BOLA, 0);

		assertThatThrownBy(() -> transfers.transfer(new TransferCommand("t-1", ADA, BOLA, naira(4_000))))
			.isInstanceOf(InsufficientFundsException.class);

		assertThat(balance(ADA)).isEqualTo(naira(1_000));
		assertThat(transferCount()).isZero();
	}

	@Test
	void retryReturnsOriginalTransferEvenWhenMoneyHasRunOut() {
		createAccount(ADA, naira(8_000));
		createAccount(BOLA, 0);
		var command = new TransferCommand("same-key", ADA, BOLA, naira(8_000));

		long first = transfers.transfer(command);
		long retry = transfers.transfer(command);

		assertThat(retry).isEqualTo(first);
		assertThat(balance(BOLA)).isEqualTo(naira(8_000));
		assertThat(transferCount()).isEqualTo(1);
	}

	@Test
	void sameKeySentAtTheSameTimeMovesMoneyOnce() throws Exception {
		createAccount(ADA, naira(100_000));
		createAccount(BOLA, 0);
		var command = new TransferCommand("same-key", ADA, BOLA, naira(8_000));

		var results = runTogether(Collections.nCopies(10, () -> transfers.transfer(command)));

		assertThat(results.failures()).isEmpty();
		assertThat(results.ids()).hasSize(10).containsOnly(results.ids().getFirst());
		assertThat(balance(ADA)).isEqualTo(naira(92_000));
		assertThat(transferCount()).isEqualTo(1);
	}

	@Test
	void competingDebitsCannotOverspend() throws Exception {
		createAccount(ADA, naira(10_000));
		createAccount(BOLA, 0);
		List<Callable<Long>> calls = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			var command = new TransferCommand("debit-" + i, ADA, BOLA, naira(8_000));
			calls.add(() -> transfers.transfer(command));
		}

		var results = runTogether(calls);

		assertThat(results.ids()).hasSize(1);
		assertThat(results.failures()).hasSize(9).allMatch(InsufficientFundsException.class::isInstance);
		assertThat(balance(ADA)).isEqualTo(naira(2_000));
		assertThat(balance(BOLA)).isEqualTo(naira(8_000));
	}

	@Test
	void oppositeTransfersDoNotDeadlock() throws Exception {
		createAccount(ADA, naira(100_000));
		createAccount(BOLA, naira(100_000));
		List<Callable<Long>> calls = new ArrayList<>();
		for (int i = 0; i < 100; i++) {
			var adaPays = new TransferCommand("ada-" + i, ADA, BOLA, naira(100));
			var bolaPays = new TransferCommand("bola-" + i, BOLA, ADA, naira(100));
			calls.add(() -> transfers.transfer(adaPays));
			calls.add(() -> transfers.transfer(bolaPays));
		}

		var results = runTogether(calls);

		assertThat(results.failures()).isEmpty();
		assertThat(balance(ADA)).isEqualTo(naira(100_000));
		assertThat(balance(BOLA)).isEqualTo(naira(100_000));
		assertThat(transferCount()).isEqualTo(200);
		assertThat(jdbc.sql("SELECT SUM(amount_kobo) FROM ledger_entries").query(Long.class).single()).isZero();
	}

	private record Results(List<Long> ids, List<Throwable> failures) {
	}

	/** Starts every call at the same moment and collects what each one did. */
	private static Results runTogether(List<Callable<Long>> calls) throws InterruptedException {
		var start = new CountDownLatch(1);
		var ids = new ArrayList<Long>();
		var failures = new ArrayList<Throwable>();
		try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
			List<Future<Long>> futures = new ArrayList<>();
			for (var call : calls) {
				futures.add(executor.submit(() -> {
					start.await();
					return call.call();
				}));
			}
			start.countDown();
			for (var future : futures) {
				try {
					ids.add(future.get());
				}
				catch (ExecutionException ex) {
					failures.add(ex.getCause());
				}
			}
		}
		return new Results(ids, failures);
	}

	private static long naira(long amount) {
		return amount * 100;
	}

	private void createAccount(long id, long balanceKobo) {
		jdbc.sql("INSERT INTO accounts (id, name, balance_kobo) VALUES (?, ?, ?)")
			.params(id, "account-" + id, balanceKobo)
			.update();
	}

	private long balance(long id) {
		return jdbc.sql("SELECT balance_kobo FROM accounts WHERE id = ?").param(id).query(Long.class).single();
	}

	private long entry(long transferId, long accountId) {
		return jdbc.sql("SELECT amount_kobo FROM ledger_entries WHERE transfer_id = ? AND account_id = ?")
			.params(transferId, accountId)
			.query(Long.class)
			.single();
	}

	private long transferCount() {
		return jdbc.sql("SELECT COUNT(*) FROM transfers").query(Long.class).single();
	}

}

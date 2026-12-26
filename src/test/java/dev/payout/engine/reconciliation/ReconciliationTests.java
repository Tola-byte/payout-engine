package dev.payout.engine.reconciliation;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;

import dev.payout.engine.TestcontainersConfiguration;
import dev.payout.engine.bank.BankClient;
import dev.payout.engine.bank.BankRouter;
import dev.payout.engine.bank.BankSimulator;
import dev.payout.engine.bank.BankTransfer;
import dev.payout.engine.payout.PayoutCommand;
import dev.payout.engine.payout.PayoutService;
import dev.payout.engine.payout.PayoutStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

@Import(TestcontainersConfiguration.class)
@SpringBootTest
@Timeout(60)
@ExtendWith(OutputCaptureExtension.class)
class ReconciliationTests {

	private static final String A = "provider-a";

	private static final String B = "provider-b";

	@Autowired
	PayoutService payouts;

	@Autowired
	JdbcClient jdbc;

	BankSimulator providerA;

	BankSimulator providerB;

	BankRouter router;

	ReconciliationService reconciliation;

	@BeforeEach
	void setUp() throws Exception {
		for (var table : List.of("ledger_entries", "transfers", "payouts", "batches", "outbox",
				"reconciliation_issues")) {
			jdbc.sql("DELETE FROM " + table).update();
		}
		jdbc.sql("DELETE FROM accounts WHERE id <> 1000").update();
		jdbc.sql("INSERT INTO accounts (id, name, balance_kobo) VALUES (1, 'Ada', 10000)").update();
		providerA = new BankSimulator(0, Duration.ofSeconds(1));
		providerB = new BankSimulator(0, Duration.ofSeconds(1));
		var timeout = Duration.ofSeconds(2);
		router = new BankRouter(List.of(new BankClient(A, providerA.url(), timeout),
				new BankClient(B, providerB.url(), timeout)), 5, Duration.ofSeconds(30));
		reconciliation = new ReconciliationService(jdbc, payouts, router);
	}

	@AfterEach
	void stopProviders() {
		providerA.close();
		providerB.close();
	}

	@Test
	void pendingPayoutThatWasPaidIsSettled() {
		long id = request();
		assign(id, A);
		pay(A, "payout-" + id, 4_000);

		reconciliation.reconcile();

		assertThat(status(id)).isEqualTo(PayoutStatus.SUCCEEDED);
		assertThat(balance()).isEqualTo(6_000);
		assertThat(reconciliation.findIssues()).isEmpty();
	}

	@Test
	void failedPayoutThatWasPaidIsFlaggedOnceAndNotChanged(CapturedOutput output) {
		long id = request();
		assign(id, A);
		pay(A, "payout-" + id, 4_000);
		payouts.markFailed(id);

		reconciliation.reconcile();
		reconciliation.reconcile();

		assertIssues(IssueType.PAID_BUT_WE_SAY_FAILED);
		assertThat(output).containsOnlyOnce("PAID_BUT_WE_SAY_FAILED for payout-" + id);
		assertThat(status(id)).isEqualTo(PayoutStatus.FAILED);
		assertThat(balance()).isEqualTo(10_000);
	}

	@Test
	void paidPayoutMissingFromTheReportIsFlagged() {
		long id = request();
		assign(id, A);
		payouts.markSucceeded(id);

		reconciliation.reconcile();

		assertIssues(IssueType.MISSING_FROM_REPORT);
	}

	@Test
	void doublePaymentWrongAmountAndUnknownReferenceAreFlagged() {
		long paidTwice = request();
		assign(paidTwice, A);
		pay(A, "payout-" + paidTwice, 4_000);
		pay(B, "payout-" + paidTwice, 4_000);
		long wrongAmount = request();
		assign(wrongAmount, A);
		pay(A, "payout-" + wrongAmount, 3_000);
		pay(A, "not-ours", 100);

		reconciliation.reconcile();

		assertIssues(IssueType.PAID_BY_WRONG_PROVIDER, IssueType.AMOUNT_DIFFERS, IssueType.UNKNOWN_REFERENCE);
		assertThat(status(wrongAmount)).isEqualTo(PayoutStatus.PENDING);
	}

	@Test
	void unreachableProviderRaisesNoFalseAlarmsAndTheOtherIsStillChecked() {
		long onA = request();
		assign(onA, A);
		payouts.markSucceeded(onA);
		long onB = request();
		assign(onB, B);
		pay(B, "payout-" + onB, 4_000);
		providerA.close();

		reconciliation.reconcile();

		assertThat(reconciliation.findIssues()).isEmpty();
		assertThat(status(onB)).isEqualTo(PayoutStatus.SUCCEEDED);
	}

	private long request() {
		String key = "p-" + System.nanoTime();
		return payouts.request(new PayoutCommand(key, 1, 4_000, "058", "0123456789")).id();
	}

	private void assign(long id, String provider) {
		jdbc.sql("UPDATE payouts SET provider = ? WHERE id = ?").params(provider, id).update();
	}

	private void pay(String provider, String reference, long amountKobo) {
		router.send(provider, new BankTransfer(reference, amountKobo, "058", "0123456789"));
	}

	private void assertIssues(IssueType... types) {
		assertThat(reconciliation.findIssues()).extracting(ReconciliationService.Issue::type)
			.containsExactlyInAnyOrder(types);
	}

	private PayoutStatus status(long id) {
		return payouts.find(id).orElseThrow().status();
	}

	private long balance() {
		return jdbc.sql("SELECT balance_kobo FROM accounts WHERE id = 1").query(Long.class).single();
	}

}

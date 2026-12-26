package dev.payout.engine.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Collections;
import java.util.List;

import dev.payout.engine.TestcontainersConfiguration;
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
class BatchTests {

	private static final long COMPANY = 1;

	private static final String ITEM = """
			{"amountKobo": 100, "bankCode": "058", "bankAccountNumber": "0123456789"}""";

	@Autowired
	BatchService batches;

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
		jdbc.sql("INSERT INTO accounts (id, name, balance_kobo) VALUES (1, 'Company', 90000)").update();
	}

	@Test
	void paysTheSalariesTheMoneyCoversAndFailsTheRest() {
		var batch = batches.submit(new BatchCommand("salaries", COMPANY, Collections.nCopies(1000, item(100))));

		assertThat(batch).isEqualTo(new Batch(batch.id(), COMPANY, 1000, 900, 0, 100));
		assertThat(held()).isEqualTo(90_000);
		assertThat(count("outbox")).isEqualTo(900);
		assertThat(batches.findPayouts(batch.id()).getLast().failureReason()).isEqualTo("INSUFFICIENT_FUNDS");
	}

	@Test
	void laterItemIsStillPaidWhenItFits() {
		var batch = batches
			.submit(new BatchCommand("salaries", COMPANY, List.of(item(80_000), item(50_000), item(10_000))));

		assertThat(batches.findPayouts(batch.id())).extracting(Payout::status)
			.containsExactly(PayoutStatus.PENDING, PayoutStatus.FAILED, PayoutStatus.PENDING);
	}

	@Test
	void retryReturnsTheSameBatchAndADifferentBatchIsRejected() {
		var command = new BatchCommand("salaries", COMPANY, List.of(item(60_000), item(60_000)));
		var first = batches.submit(command);

		assertThat(batches.submit(command)).isEqualTo(first);
		assertThatThrownBy(() -> batches.submit(new BatchCommand("salaries", COMPANY, List.of(item(1)))))
			.isInstanceOf(IdempotencyKeyReusedException.class);
		assertThat(held()).isEqualTo(60_000);
		assertThat(count("payouts")).isEqualTo(2);
	}

	@Test
	void apiAcceptsABatchAndRejectsBadOnes() {
		assertThat(post("/batches", "b-1", batchOf(ITEM))).hasStatus(202)
			.bodyJson()
			.extractingPath("$.pending")
			.isEqualTo(1);
		assertThat(post("/batches", "empty", batchOf(""))).hasStatus(400);
		assertThat(post("/batches", "bad-item", batchOf(ITEM.replace("100", "-1")))).hasStatus(400);
		assertThat(post("/batches", "too-many", batchOf(String.join(",", Collections.nCopies(1001, ITEM)))))
			.hasStatus(400);
		assertThat(post("/payouts", "batch:1:0", ITEM.replace("{", "{\"accountId\": 1, "))).hasStatus(400);
		assertThat(count("payouts")).isEqualTo(1);
	}

	private MvcTestResult post(String uri, String key, String body) {
		return MockMvcTester.from(context)
			.post()
			.uri(uri)
			.header("Idempotency-Key", key)
			.contentType(MediaType.APPLICATION_JSON)
			.content(body)
			.exchange();
	}

	private static String batchOf(String items) {
		return "{\"accountId\": 1, \"items\": [" + items + "]}";
	}

	private static BatchCommand.Item item(long amountKobo) {
		return new BatchCommand.Item(amountKobo, "058", "0123456789");
	}

	private long held() {
		return jdbc.sql("SELECT held_kobo FROM accounts WHERE id = 1").query(Long.class).single();
	}

	private long count(String table) {
		return jdbc.sql("SELECT COUNT(*) FROM " + table).query(Long.class).single();
	}

}

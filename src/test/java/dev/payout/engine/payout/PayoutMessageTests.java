package dev.payout.engine.payout;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.util.List;

import dev.payout.engine.TestcontainersConfiguration;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import tools.jackson.databind.json.JsonMapper;

/** Checks that the worker understands the messages the services write. */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class PayoutMessageTests {

	@Autowired
	PayoutService payouts;

	@Autowired
	BatchService batches;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	JsonMapper json;

	@BeforeEach
	void resetDatabase() {
		for (var table : List.of("ledger_entries", "transfers", "payouts", "batches", "outbox")) {
			jdbc.sql("DELETE FROM " + table).update();
		}
		jdbc.sql("DELETE FROM accounts WHERE id <> 1000").update();
		jdbc.sql("INSERT INTO accounts (id, name, balance_kobo) VALUES (1, 'Ada', 10000)").update();
	}

	@Test
	void workerReadsASinglePayout() {
		long id = payouts.request(new PayoutCommand("p-1", 1, 100, "058", "0123456789")).id();

		assertWorkerSubmits("058", id);
	}

	@Test
	void workerReadsABatchPayout() {
		var batch = batches.submit(new BatchCommand("b-1", 1, List.of(new BatchCommand.Item(100, "044", "0123456789"))));
		long id = batches.findPayouts(batch.id()).getFirst().id();

		assertWorkerSubmits("044", id);
	}

	private void assertWorkerSubmits(String bankCode, long payoutId) {
		var message = jdbc.sql("SELECT message_key, payload FROM outbox")
			.query((row, number) -> new ConsumerRecord<>(PayoutService.PAYOUT_REQUESTED, 0, 0,
					row.getString("message_key"), row.getString("payload")))
			.single();
		assertThat(message.key()).isEqualTo(String.valueOf(payoutId));

		BankLanes lanes = mock();
		new PayoutWorker(null, null, lanes, json).onPayoutRequested(message);

		verify(lanes).submit(bankCode, payoutId);
	}

}

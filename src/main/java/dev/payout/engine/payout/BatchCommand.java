package dev.payout.engine.payout;

import java.util.List;

/** A request to pay many bank accounts from one account. */
public record BatchCommand(String idempotencyKey, long accountId, List<Item> items) {

	public BatchCommand {
		items = List.copyOf(items);
	}

	public record Item(long amountKobo, String bankCode, String bankAccountNumber) {

		public Item {
			if (amountKobo <= 0) {
				throw new IllegalArgumentException("amountKobo must be positive");
			}
		}

	}

}

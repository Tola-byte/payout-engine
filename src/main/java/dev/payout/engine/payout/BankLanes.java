package dev.payout.engine.payout;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * Gives each bank its own small pool of workers, so payouts to a slow bank wait for each
 * other and not for anyone else. Nothing is lost if the app stops with payouts waiting
 * here: they are still PENDING in the database, and the requery job finds them.
 */
@Component
public class BankLanes implements AutoCloseable {

	private static final Logger log = LoggerFactory.getLogger(BankLanes.class);

	private static final int WORKERS_PER_BANK = 5;

	private static final int MAX_WAITING_PER_BANK = 2000;

	private final PayoutProcessor processor;

	private final Map<String, ExecutorService> lanes = new ConcurrentHashMap<>();

	private final Set<Long> queued = ConcurrentHashMap.newKeySet();

	public BankLanes(PayoutProcessor processor) {
		this.processor = processor;
	}

	/** Queues an attempt in the bank's lane, unless this payout is already there. */
	public void submit(String bankCode, long payoutId) {
		if (!queued.add(payoutId)) {
			return;
		}
		try {
			lanes.computeIfAbsent(bankCode, code -> newLane()).execute(() -> {
				try {
					processor.process(payoutId);
				}
				catch (RuntimeException ex) {
					log.error("Attempt failed for payout {}", payoutId, ex);
				}
				finally {
					queued.remove(payoutId);
				}
			});
		}
		catch (RejectedExecutionException ex) {
			queued.remove(payoutId);
			log.warn("Bank {} has too many payouts waiting; payout {} will be tried later", bankCode, payoutId);
		}
	}

	private static ExecutorService newLane() {
		var lane = new ThreadPoolExecutor(WORKERS_PER_BANK, WORKERS_PER_BANK, 30, TimeUnit.SECONDS,
				new ArrayBlockingQueue<>(MAX_WAITING_PER_BANK), Thread.ofVirtual().factory());
		lane.allowCoreThreadTimeOut(true);
		return lane;
	}

	/** Drops what is still waiting and gives running bank calls a moment to finish. */
	@Override
	public void close() throws InterruptedException {
		for (var lane : lanes.values()) {
			lane.shutdown();
			((ThreadPoolExecutor) lane).getQueue().clear();
		}
		for (var lane : lanes.values()) {
			lane.awaitTermination(10, TimeUnit.SECONDS);
		}
	}

}

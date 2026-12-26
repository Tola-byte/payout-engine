package dev.payout.engine.bank;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

/**
 * A fake bank with its own HTTP server. The last digit of the account number picks how it behaves:
 * <ul>
 * <li>1: declines the transfer</li>
 * <li>2: pays, but answers too late</li>
 * <li>3: the first request gets stuck, and only reaches the bank after the caller has timed out</li>
 * <li>anything else: pays straight away</li>
 * </ul>
 * It keeps everything in memory, so it forgets its payments when it restarts.
 */
@Component
@ConditionalOnProperty("bank.simulator.enabled")
public class BankSimulator implements AutoCloseable {

	private final JsonMapper json = new JsonMapper();

	private final Map<String, String> statusByReference = new ConcurrentHashMap<>();

	private final Set<String> stuckOnce = ConcurrentHashMap.newKeySet();

	private final AtomicInteger requestsHandled = new AtomicInteger();

	private final HttpServer server;

	private final Duration delay;

	/** The delay must be longer than the caller's timeout. */
	public BankSimulator(@Value("${bank.simulator.port}") int port,
			@Value("${bank.simulator.delay:8s}") Duration delay) throws IOException {
		this.delay = delay;
		this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
		this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		this.server.createContext("/transfers", this::handle);
		this.server.start();
	}

	public String url() {
		return "http://localhost:" + server.getAddress().getPort();
	}

	/** How many separate payments left the bank. */
	public long paymentCount() {
		return statusByReference.values().stream().filter("PAID"::equals).count();
	}

	/** How many transfer requests reached the bank, including repeats. */
	public int requestsHandled() {
		return requestsHandled.get();
	}

	@Override
	public void close() {
		server.stop(0);
	}

	private void handle(HttpExchange exchange) throws IOException {
		try (exchange) {
			if (exchange.getRequestMethod().equals("POST")) {
				send(exchange);
			}
			else {
				String path = exchange.getRequestURI().getPath();
				String status = statusByReference.get(path.substring(path.lastIndexOf('/') + 1));
				answer(exchange, status == null ? 404 : 200, status == null ? "NOT_FOUND" : status);
			}
		}
	}

	private void send(HttpExchange exchange) throws IOException {
		var transfer = json.readValue(exchange.getRequestBody().readAllBytes(), BankTransfer.class);
		char behaviour = transfer.accountNumber().charAt(transfer.accountNumber().length() - 1);
		if (behaviour == '3' && stuckOnce.add(transfer.reference())) {
			pause();
		}
		// A repeated reference gets the original answer and is not paid again.
		String status = statusByReference.computeIfAbsent(transfer.reference(),
				reference -> behaviour == '1' ? "FAILED" : "PAID");
		requestsHandled.incrementAndGet();
		if (behaviour == '2') {
			pause();
		}
		answer(exchange, 200, status);
	}

	private void pause() {
		try {
			Thread.sleep(delay);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	private void answer(HttpExchange exchange, int code, String status) throws IOException {
		byte[] body = json.writeValueAsBytes(Map.of("status", status));
		exchange.getResponseHeaders().set("Content-Type", "application/json");
		exchange.sendResponseHeaders(code, body.length);
		exchange.getResponseBody().write(body);
	}

}

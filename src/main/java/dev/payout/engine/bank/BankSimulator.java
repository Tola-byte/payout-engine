package dev.payout.engine.bank;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.json.JsonMapper;

/**
 * A fake provider with its own HTTP server and its own memory. The last digit of the account number picks how it behaves:
 * <ul>
 * <li>1: declines the transfer</li>
 * <li>2: pays, but answers too late</li>
 * <li>3: the first request gets stuck, and only reaches the bank after the caller has timed out</li>
 * <li>5: unpredictable, a random mix of the above plus server errors</li>
 * <li>anything else: pays straight away</li>
 * </ul>
 * It keeps everything in memory, so it forgets its payments when it restarts.
 */
public class BankSimulator implements AutoCloseable {

	private final JsonMapper json = new JsonMapper();

	private record Payment(String reference, long amountKobo, String status, Instant at) {
	}

	private final Map<String, Payment> payments = new ConcurrentHashMap<>();

	private final Set<String> stuckOnce = ConcurrentHashMap.newKeySet();

	private final AtomicInteger requestsHandled = new AtomicInteger();

	private final HttpServer server;

	private final Duration delay;

	private final Duration latency;

	public BankSimulator(int port, Duration delay) throws IOException {
		this(port, delay, Duration.ZERO);
	}

	/** The delay is for misbehaving, and must be longer than the caller's timeout. The latency applies to every transfer. */
	public BankSimulator(int port, Duration delay, Duration latency) throws IOException {
		this.delay = delay;
		this.latency = latency;
		this.server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
		this.server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
		this.server.createContext("/transfers", this::handle);
		this.server.createContext("/settlements", this::report);
		this.server.start();
	}

	public String url() {
		return "http://localhost:" + server.getAddress().getPort();
	}

	/** How many separate payments left the bank. */
	public long paymentCount() {
		return settledSince(Instant.EPOCH).size();
	}

	public List<SettledTransfer> settledSince(Instant from) {
		return payments.values()
			.stream()
			.filter(payment -> payment.status().equals("PAID") && !payment.at().isBefore(from))
			.map(payment -> new SettledTransfer(payment.reference(), payment.amountKobo()))
			.toList();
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
				Payment payment = payments.get(path.substring(path.lastIndexOf('/') + 1));
				answer(exchange, payment == null ? 404 : 200, payment == null ? "NOT_FOUND" : payment.status());
			}
		}
	}

	private void send(HttpExchange exchange) throws IOException {
		var transfer = json.readValue(exchange.getRequestBody().readAllBytes(), BankTransfer.class);
		pause(latency);
		char behaviour = transfer.accountNumber().charAt(transfer.accountNumber().length() - 1);
		if (behaviour == '5') {
			sendUnpredictably(exchange, transfer);
			return;
		}
		if (behaviour == '3' && stuckOnce.add(transfer.reference())) {
			pause();
		}
		String status = pay(transfer, behaviour == '1');
		if (behaviour == '2') {
			pause();
		}
		answer(exchange, 200, status);
	}

	private void sendUnpredictably(HttpExchange exchange, BankTransfer transfer) throws IOException {
		var random = ThreadLocalRandom.current();
		int mood = random.nextInt(6);
		if (mood == 0) {
			answer(exchange, 500, "ERROR");
			return;
		}
		if (mood == 1) {
			pause();
		}
		String status = pay(transfer, random.nextInt(5) == 0);
		if (mood == 2) {
			pause();
		}
		answer(exchange, mood == 3 ? 500 : 200, mood == 3 ? "ERROR" : status);
	}

	/** A repeated reference gets the original answer and is not paid again. */
	private String pay(BankTransfer transfer, boolean decline) {
		Payment payment = payments.computeIfAbsent(transfer.reference(), reference -> new Payment(reference,
				transfer.amountKobo(), decline ? "FAILED" : "PAID", Instant.now()));
		requestsHandled.incrementAndGet();
		return payment.status();
	}

	private void report(HttpExchange exchange) throws IOException {
		try (exchange) {
			String query = exchange.getRequestURI().getQuery();
			write(exchange, 200, settledSince(Instant.parse(query.substring("from=".length()))));
		}
	}

	private void pause() {
		pause(delay);
	}

	private static void pause(Duration duration) {
		try {
			Thread.sleep(duration);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	private void answer(HttpExchange exchange, int code, String status) throws IOException {
		write(exchange, code, Map.of("status", status));
	}

	private void write(HttpExchange exchange, int code, Object content) throws IOException {
		byte[] body = json.writeValueAsBytes(content);
		exchange.getResponseHeaders().set("Content-Type", "application/json");
		exchange.sendResponseHeaders(code, body.length);
		exchange.getResponseBody().write(body);
	}

}

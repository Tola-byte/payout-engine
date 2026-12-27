import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Posts payouts as fast as a number of clients can, each waiting for an answer before
 * sending the next one. Usage: java ApiLoad.java [clients] [seconds] [accounts]
 */
public class ApiLoad {

	private static final int WARM_UP_SECONDS = 4;

	public static void main(String[] args) throws Exception {
		int clients = Integer.parseInt(args[0]);
		int seconds = Integer.parseInt(args[1]);
		int accounts = Integer.parseInt(args[2]);
		var http = HttpClient.newHttpClient();
		run(http, clients, WARM_UP_SECONDS, accounts);
		List<Long> micros = run(http, clients, seconds, accounts);
		micros.sort(null);
		System.out.printf("%d clients, %d account(s): %d requests/s, p50 %.1f ms, p95 %.1f ms, p99 %.1f ms%n", clients,
				accounts, micros.size() / seconds, at(micros, 0.50), at(micros, 0.95), at(micros, 0.99));
	}

	private static List<Long> run(HttpClient http, int clients, int seconds, int accounts) throws Exception {
		long end = System.nanoTime() + seconds * 1_000_000_000L;
		String run = Long.toString(System.nanoTime());
		var executor = Executors.newFixedThreadPool(clients);
		List<Callable<List<Long>>> tasks = new ArrayList<>();
		for (int c = 0; c < clients; c++) {
			String prefix = run + "-" + c + "-";
			tasks.add(() -> {
				List<Long> micros = new ArrayList<>();
				for (int i = 0; System.nanoTime() < end; i++) {
					int account = 1 + ThreadLocalRandom.current().nextInt(accounts);
					var request = HttpRequest.newBuilder(URI.create("http://localhost:8080/payouts"))
						.header("Content-Type", "application/json")
						.header("Idempotency-Key", prefix + i)
						.POST(HttpRequest.BodyPublishers.ofString("""
								{"accountId": %d, "amountKobo": 100, "bankCode": "058", "bankAccountNumber": "0000000000"}
								""".formatted(account)))
						.build();
					long start = System.nanoTime();
					var response = http.send(request, BodyHandlers.ofString());
					micros.add((System.nanoTime() - start) / 1000);
					if (response.statusCode() != 202) {
						throw new IllegalStateException(response.statusCode() + " " + response.body());
					}
				}
				return micros;
			});
		}
		List<Long> all = new ArrayList<>();
		for (var result : executor.invokeAll(tasks)) {
			all.addAll(result.get());
		}
		executor.shutdown();
		return all;
	}

	private static double at(List<Long> sorted, double percentile) {
		return sorted.get((int) (sorted.size() * percentile)) / 1000.0;
	}

}

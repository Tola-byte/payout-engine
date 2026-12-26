package dev.payout.engine.bank;

import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/** Talks to one provider. */
public class BankClient {

	private static final Logger log = LoggerFactory.getLogger(BankClient.class);

	private final String name;

	private final RestClient http;

	public BankClient(String name, String baseUrl, Duration timeout) {
		this.name = name;
		var requests = new JdkClientHttpRequestFactory(HttpClient.newBuilder().connectTimeout(timeout).build());
		requests.setReadTimeout(timeout);
		this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(requests).build();
	}

	private record Answer(String status) {
	}

	public String name() {
		return name;
	}

	public BankResult send(BankTransfer transfer) {
		try {
			return toResult(http.post()
				.uri("/transfers")
				.contentType(MediaType.APPLICATION_JSON)
				.body(transfer)
				.retrieve()
				.body(Answer.class));
		}
		catch (RestClientException ex) {
			BankResult result = unknown(transfer.reference(), ex);
			Throwable cause = ex.getCause();
			boolean neverConnected = cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException;
			return neverConnected ? BankResult.NOT_SENT : result;
		}
	}

	public BankResult find(String reference) {
		try {
			return toResult(http.get().uri("/transfers/{reference}", reference).retrieve().body(Answer.class));
		}
		catch (HttpClientErrorException.NotFound ex) {
			return BankResult.NOT_FOUND;
		}
		catch (RestClientException ex) {
			return unknown(reference, ex);
		}
	}

	/** Everything the provider paid since the given time. Throws if the report can't be read. */
	public List<SettledTransfer> settledSince(Instant from) {
		List<SettledTransfer> report = http.get()
			.uri("/settlements?from={from}", from)
			.retrieve()
			.body(new ParameterizedTypeReference<>() {
			});
		if (report == null) {
			throw new RestClientException("Empty settlement report from " + name);
		}
		return report;
	}

	/** Only a clear PAID or FAILED counts as an answer. */
	private static BankResult toResult(Answer answer) {
		return switch (answer == null ? null : answer.status()) {
			case "PAID" -> BankResult.PAID;
			case "FAILED" -> BankResult.FAILED;
			case null, default -> BankResult.UNKNOWN;
		};
	}

	private BankResult unknown(String reference, RestClientException ex) {
		log.warn("No clear answer from {} for {}: {}", name, reference, ex.getMessage());
		return BankResult.UNKNOWN;
	}

}

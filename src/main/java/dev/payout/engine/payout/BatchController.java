package dev.payout.engine.payout;

import java.util.List;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/batches")
public class BatchController {

	private final BatchService batches;

	public BatchController(BatchService batches) {
		this.batches = batches;
	}

	public record BatchRequest(@NotNull Long accountId,
			@NotNull @Size(min = 1, max = 1000) List<@NotNull @Valid ItemRequest> items) {
	}

	public record ItemRequest(@NotNull @Positive Long amountKobo,
			@NotNull @Pattern(regexp = "[0-9]{3,6}") String bankCode,
			@NotNull @Pattern(regexp = "[0-9]{10}") String bankAccountNumber) {
	}

	@PostMapping
	@ResponseStatus(HttpStatus.ACCEPTED)
	public Batch create(@RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String key,
			@Valid @RequestBody BatchRequest request) {
		var items = request.items()
			.stream()
			.map(item -> new BatchCommand.Item(item.amountKobo(), item.bankCode(), item.bankAccountNumber()))
			.toList();
		return batches.submit(new BatchCommand(key, request.accountId(), items));
	}

	@GetMapping("/{id}")
	public ResponseEntity<Batch> get(@PathVariable long id) {
		return ResponseEntity.of(batches.find(id));
	}

	/** Every payout in the batch, including why any of them failed. */
	@GetMapping("/{id}/payouts")
	public List<Payout> payouts(@PathVariable long id) {
		return batches.findPayouts(id);
	}

}

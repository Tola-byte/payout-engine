package dev.payout.engine.payout;

import dev.payout.engine.ledger.InsufficientFundsException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/payouts")
public class PayoutController {

	private final PayoutService payouts;

	public PayoutController(PayoutService payouts) {
		this.payouts = payouts;
	}

	public record PayoutRequest(@NotNull Long accountId, @NotNull @Positive Long amountKobo,
			@NotNull @Pattern(regexp = "[0-9]{3,6}") String bankCode,
			@NotNull @Pattern(regexp = "[0-9]{10}") String bankAccountNumber) {
	}

	/** 202 Accepted: we have taken the request, but the bank hasn't paid yet. */
	@PostMapping
	@ResponseStatus(HttpStatus.ACCEPTED)
	public Payout create(@RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String key,
			@Valid @RequestBody PayoutRequest request) {
		return payouts.request(new PayoutCommand(key, request.accountId(), request.amountKobo(), request.bankCode(),
				request.bankAccountNumber()));
	}

	@GetMapping("/{id}")
	public ResponseEntity<Payout> get(@PathVariable long id) {
		return ResponseEntity.of(payouts.find(id));
	}

	@ExceptionHandler
	ProblemDetail handle(InsufficientFundsException ex) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_CONTENT, ex.getMessage());
	}

	@ExceptionHandler
	ProblemDetail handle(AccountNotFoundException ex) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
	}

	@ExceptionHandler
	ProblemDetail handle(IdempotencyKeyReusedException ex) {
		return ProblemDetail.forStatusAndDetail(HttpStatus.CONFLICT, ex.getMessage());
	}

	/** Two accounts used the same key at the same moment, and the unique constraint stopped the second. */
	@ExceptionHandler
	ProblemDetail handle(DuplicateKeyException ex) {
		return handle(new IdempotencyKeyReusedException());
	}

}

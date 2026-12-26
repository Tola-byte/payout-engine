package dev.payout.engine.payout;

import dev.payout.engine.ledger.InsufficientFundsException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@RestControllerAdvice
class PayoutExceptionHandler {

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

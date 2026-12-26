package dev.payout.engine.reconciliation;

import java.util.List;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class ReconciliationController {

	private final ReconciliationService reconciliation;

	public ReconciliationController(ReconciliationService reconciliation) {
		this.reconciliation = reconciliation;
	}

	@GetMapping("/reconciliation/issues")
	public List<ReconciliationService.Issue> issues() {
		return reconciliation.findIssues();
	}

}

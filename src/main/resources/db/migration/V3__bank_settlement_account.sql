-- Our own account that receives the ledger side of every completed payout, so entries still sum to zero.
-- Its id must match PayoutService.SETTLEMENT_ACCOUNT_ID.
INSERT INTO accounts (id, name) VALUES (1000, 'Bank settlement');

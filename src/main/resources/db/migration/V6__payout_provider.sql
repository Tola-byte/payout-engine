-- The provider that has, or might have, this payout. NULL means it has definitely not been sent.
ALTER TABLE payouts ADD COLUMN provider VARCHAR(50) NULL;

-- Everything sent before this migration went to the only bank connection we had.
UPDATE payouts SET provider = 'provider-a' WHERE attempts > 0;

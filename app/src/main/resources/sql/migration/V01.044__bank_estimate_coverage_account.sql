ALTER TABLE investory.bank_review_decision
    ADD COLUMN estimate_coverage_account_id bigint REFERENCES investory.bank_ledger_account(id),
    ADD CONSTRAINT bank_review_estimate_coverage_account_check
        CHECK (estimate_coverage_account_id IS NULL OR kind = 'ESTIMATED_ALLOCATION');

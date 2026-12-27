ALTER TABLE investory.bank_review_decision
    DROP CONSTRAINT bank_review_decision_kind_check,
    ADD CONSTRAINT bank_review_decision_kind_check
        CHECK (kind IN ('INCOME', 'SPENDING', 'TAX', 'ESTIMATED_ALLOCATION', 'REFUND',
                        'REIMBURSEMENT', 'REVERSAL', 'REVIEW', 'EXCEPTIONAL'));

CREATE TABLE investory.bank_review_normalization_exclusion (
    statement_id bigint NOT NULL,
    source_ordinal integer NOT NULL,
    reason text CHECK (reason IS NULL OR length(reason) BETWEEN 1 AND 500),
    PRIMARY KEY (statement_id, source_ordinal),
    FOREIGN KEY (statement_id, source_ordinal)
        REFERENCES investory.bank_ledger_transaction (statement_id, source_ordinal)
);

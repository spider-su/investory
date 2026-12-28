CREATE TABLE investory.bank_review_adjustment_allocation (
    statement_id bigint NOT NULL,
    source_ordinal integer NOT NULL,
    original_statement_id bigint NOT NULL,
    original_source_ordinal integer NOT NULL,
    amount numeric NOT NULL CHECK (amount > 0),
    PRIMARY KEY (statement_id, source_ordinal, original_statement_id, original_source_ordinal),
    FOREIGN KEY (statement_id, source_ordinal)
        REFERENCES investory.bank_review_decision(statement_id, source_ordinal) ON DELETE CASCADE,
    FOREIGN KEY (original_statement_id, original_source_ordinal)
        REFERENCES investory.bank_ledger_transaction(statement_id, source_ordinal)
);

CREATE INDEX bank_review_adjustment_original_idx ON investory.bank_review_adjustment_allocation
    (original_statement_id, original_source_ordinal);

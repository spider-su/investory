CREATE TABLE investory.bank_review_decision (
    statement_id bigint NOT NULL,
    source_ordinal integer NOT NULL,
    kind varchar(16) NOT NULL CHECK (kind IN ('INCOME', 'SPENDING', 'REFUND', 'REIMBURSEMENT', 'REVERSAL', 'REVIEW')),
    related_statement_id bigint,
    related_source_ordinal integer,
    PRIMARY KEY (statement_id, source_ordinal),
    FOREIGN KEY (statement_id, source_ordinal)
        REFERENCES investory.bank_ledger_transaction(statement_id, source_ordinal),
    FOREIGN KEY (related_statement_id, related_source_ordinal)
        REFERENCES investory.bank_ledger_transaction(statement_id, source_ordinal) MATCH FULL,
    CHECK ((kind IN ('REFUND', 'REIMBURSEMENT', 'REVERSAL')) = (related_statement_id IS NOT NULL))
);

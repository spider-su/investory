ALTER TABLE investory.bank_ledger_statement
    DROP CONSTRAINT bank_ledger_statement_account_id_daterange_excl;

CREATE TABLE investory.bank_ledger_duplicate_booking (
    statement_id bigint NOT NULL REFERENCES investory.bank_ledger_statement(id) ON DELETE RESTRICT,
    source_ordinal integer NOT NULL CHECK (source_ordinal >= 1),
    canonical_statement_id bigint NOT NULL CHECK (canonical_statement_id <> statement_id),
    canonical_source_ordinal integer NOT NULL,
    PRIMARY KEY (statement_id, source_ordinal),
    UNIQUE (statement_id, canonical_statement_id, canonical_source_ordinal),
    FOREIGN KEY (canonical_statement_id, canonical_source_ordinal)
        REFERENCES investory.bank_ledger_transaction(statement_id, source_ordinal) ON DELETE RESTRICT
);

CREATE TRIGGER bank_ledger_duplicate_booking_immutable
    BEFORE DELETE OR UPDATE ON investory.bank_ledger_duplicate_booking
    FOR EACH ROW EXECUTE FUNCTION investory.shared_fn_reject_import_evidence_mutation();

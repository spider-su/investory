ALTER TABLE investory.bank_review_decision
    DROP CONSTRAINT bank_review_decision_kind_check,
    ADD CONSTRAINT bank_review_decision_kind_check
        CHECK (kind IN ('INCOME', 'SPENDING', 'TAX', 'ESTIMATED_ALLOCATION', 'REFUND',
                        'REIMBURSEMENT', 'REVERSAL', 'REVIEW', 'EXCEPTIONAL',
                        'INVESTMENT_FUNDING', 'FX_EXCHANGE', 'COMPENSATION'));

CREATE TABLE investory.bank_review_manifest_audit (
    portfolio_id bigint NOT NULL REFERENCES investory.portfolios(id) ON DELETE RESTRICT,
    manifest_id varchar(80) NOT NULL,
    request_sha256 varchar(64) NOT NULL CHECK (request_sha256 ~ '^[a-f0-9]{64}$'),
    preview_sha256 varchar(64) NOT NULL CHECK (preview_sha256 ~ '^[a-f0-9]{64}$'),
    applied_by text NOT NULL CHECK (btrim(applied_by) <> ''),
    applied_at timestamptz NOT NULL DEFAULT now(),
    reconciliation jsonb NOT NULL,
    PRIMARY KEY (portfolio_id, manifest_id)
);

CREATE TRIGGER bank_review_manifest_audit_immutable
    BEFORE DELETE OR UPDATE ON investory.bank_review_manifest_audit
    FOR EACH ROW EXECUTE FUNCTION investory.shared_fn_reject_import_evidence_mutation();

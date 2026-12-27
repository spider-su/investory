CREATE TABLE investory.bank_review_incomplete_approval (
    revision bigint GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    portfolio_id bigint NOT NULL,
    planning_year integer NOT NULL,
    approved_at timestamptz NOT NULL DEFAULT now(),
    approved_by text NOT NULL,
    reason text NOT NULL CHECK (length(btrim(reason)) BETWEEN 1 AND 500),
    evidence jsonb NOT NULL,
    FOREIGN KEY (portfolio_id, planning_year)
        REFERENCES investory.retirement_planning_years(portfolio_id, planning_year) ON DELETE RESTRICT
);

CREATE INDEX bank_review_incomplete_approval_year_idx
    ON investory.bank_review_incomplete_approval (portfolio_id, planning_year, revision DESC);

CREATE TRIGGER bank_review_incomplete_approval_immutable
    BEFORE DELETE OR UPDATE ON investory.bank_review_incomplete_approval
    FOR EACH ROW EXECUTE FUNCTION investory.shared_fn_reject_import_evidence_mutation();

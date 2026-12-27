CREATE TABLE investory.retirement_planning_year_revision (
    planning_year_id bigint NOT NULL REFERENCES investory.retirement_planning_years(id) ON DELETE RESTRICT,
    revision integer NOT NULL CHECK (revision > 0),
    state jsonb NOT NULL,
    archived_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (planning_year_id, revision)
);

INSERT INTO investory.retirement_planning_year_revision (planning_year_id, revision, state)
SELECT id, 1, state
FROM investory.retirement_planning_years
WHERE status = 'CLOSED';

CREATE FUNCTION investory.archive_planning_year_approval() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.status = 'CLOSED' AND (TG_OP = 'INSERT' OR OLD.status IS DISTINCT FROM 'CLOSED') THEN
        INSERT INTO investory.retirement_planning_year_revision (planning_year_id, revision, state)
        SELECT NEW.id, COALESCE(MAX(revision), 0) + 1, NEW.state
        FROM investory.retirement_planning_year_revision
        WHERE planning_year_id = NEW.id;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER archive_planning_year_approval
    AFTER INSERT OR UPDATE OF status ON investory.retirement_planning_years
    FOR EACH ROW EXECUTE FUNCTION investory.archive_planning_year_approval();

CREATE TRIGGER planning_year_approval_revision_immutable
    BEFORE DELETE OR UPDATE ON investory.retirement_planning_year_revision
    FOR EACH ROW EXECUTE FUNCTION investory.shared_fn_reject_import_evidence_mutation();

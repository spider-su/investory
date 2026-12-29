ALTER TABLE investory.bank_spending_assignment
    DROP CONSTRAINT bank_spending_assignment_treatment_check,
    ADD CONSTRAINT bank_spending_assignment_treatment_check
        CHECK (treatment IN ('RECURRING', 'ANNUAL_EXTRA', 'OUTSIDE_BUDGET'));

ALTER TABLE investory.bank_spending_rule
    DROP CONSTRAINT bank_spending_rule_treatment_check,
    ADD CONSTRAINT bank_spending_rule_treatment_check
        CHECK (treatment IN ('RECURRING', 'ANNUAL_EXTRA', 'OUTSIDE_BUDGET'));

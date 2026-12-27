ALTER TABLE investory.bank_review_decision
    DROP CONSTRAINT bank_review_decision_kind_check,
    ALTER COLUMN kind TYPE varchar(20),
    ADD CONSTRAINT bank_review_decision_kind_check
        CHECK (kind IN ('INCOME', 'SPENDING', 'TAX', 'ESTIMATED_ALLOCATION', 'REFUND',
                        'REIMBURSEMENT', 'REVERSAL', 'REVIEW'));
